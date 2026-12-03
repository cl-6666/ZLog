package com.cl.test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

final class LogSequenceVerifier {
    private static final int SEQUENCES_PER_BLOCK = 32 * 1024;
    private static final int MAX_LINE_LENGTH = 128;
    private static final Pattern DAILY_FILE_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern TIMESTAMP =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} [+-]\\d{4}");

    private final String prefix;
    private final Map<Long, BitSet> seen = new HashMap<>();
    private final byte[] buffer = new byte[8192];
    private final Cursor singleFile = new Cursor();
    private final Map<File, Cursor> dailyFiles = new HashMap<>();
    private long bytesRead;
    private long producerId;
    private long highestSequence;
    private long unique;
    private long duplicates;
    private long outOfOrder;
    private long invalid;

    private static final class Cursor {
        final StringBuilder line = new StringBuilder(MAX_LINE_LENGTH);
        long offset;
        long lastModified;
        long highestSequence;
        boolean lineTooLong;
    }

    LogSequenceVerifier(String runId) {
        prefix = runId + '\t';
    }

    Report scan(File file, boolean finished) throws IOException {
        if (file.exists()) {
            readFile(file, singleFile);
        } else if (singleFile.offset > 0) {
            throw new IOException("日志文件已不存在");
        }
        if (finished) {
            finishFile(singleFile);
        }
        return report();
    }

    Report scanDailyFiles(File directory, boolean finished) throws IOException {
        if (!directory.exists() && dailyFiles.isEmpty()) {
            return report();
        }
        File[] files = directory.listFiles((dir, name) -> DAILY_FILE_NAME.matcher(name).matches());
        if (files == null) {
            throw new IOException("无法读取测试日志目录");
        }
        Arrays.sort(files);
        for (File file : files) {
            Cursor cursor = dailyFiles.computeIfAbsent(file, ignored -> new Cursor());
            try {
                readFile(file, cursor);
            } catch (FileNotFoundException e) {
                if (file.exists()) {
                    throw e;
                }
                // The printer can clean an expired file after the directory listing.
            }
        }
        checkMissingDailyFiles(finished);
        return report();
    }

    private void readFile(File file, Cursor cursor) throws IOException {
        long modified = file.lastModified();
        if (modified > 0) {
            cursor.lastModified = modified;
        }
        if (cursor.offset > 0 && file.length() == cursor.offset) {
            return;
        }
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long remaining = input.length() - cursor.offset;
            if (remaining < 0) {
                throw new IOException("日志文件被截断（" + file.getName() + "）");
            }
            input.seek(cursor.offset);
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (count < 0) {
                    throw new IOException("读取时日志文件被截断（" + file.getName() + "）");
                }
                for (int i = 0; i < count; i++) {
                    acceptByte(cursor, buffer[i]);
                }
                cursor.offset += count;
                bytesRead += count;
                remaining -= count;
            }
        }
    }

    private void checkMissingDailyFiles(boolean finished) throws IOException {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<File, Cursor>> entries = dailyFiles.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<File, Cursor> entry = entries.next();
            Cursor cursor = entry.getValue();
            if (!entry.getKey().exists()) {
                if (cursor.offset > 0 && (cursor.lastModified == 0
                        || now - cursor.lastModified <= ZLogApplication.FILE_LOG_RETENTION_MILLIS)) {
                    throw new IOException("日志文件已不存在（" + entry.getKey().getName() + "）");
                }
                finishFile(cursor);
                entries.remove();
            } else if (finished) {
                finishFile(cursor);
            }
        }
    }

    private void finishFile(Cursor cursor) {
        if (cursor.line.length() > 0) {
            invalid++;
            cursor.line.setLength(0);
            cursor.lineTooLong = false;
        }
    }

    private Report report() {
        return new Report(bytesRead, highestSequence, unique, duplicates, outOfOrder, invalid);
    }

    private void acceptByte(Cursor cursor, byte value) {
        if (value == '\n') {
            if (cursor.lineTooLong) {
                invalid++;
            } else {
                verifyLine(cursor, cursor.line.toString());
            }
            cursor.line.setLength(0);
            cursor.lineTooLong = false;
        } else if (cursor.line.length() < MAX_LINE_LENGTH) {
            cursor.line.append((char) (value & 0xff));
        } else {
            cursor.lineTooLong = true;
        }
    }

    private void verifyLine(Cursor cursor, String record) {
        int runIdStart = 0;
        if (!record.startsWith(prefix)) {
            int timestampEnd = record.indexOf('\t');
            if (timestampEnd < 0 || !TIMESTAMP.matcher(record.substring(0, timestampEnd)).matches()
                    || !record.startsWith(prefix, timestampEnd + 1)) {
                invalid++;
                return;
            }
            runIdStart = timestampEnd + 1;
        }
        int threadStart = runIdStart + prefix.length();
        int separator = record.indexOf('\t', threadStart);
        if (separator < 0) {
            invalid++;
            return;
        }
        long thread;
        long sequence;
        try {
            thread = Long.parseLong(record.substring(threadStart, separator));
            sequence = Long.parseLong(record.substring(separator + 1));
        } catch (NumberFormatException e) {
            invalid++;
            return;
        }
        if (thread <= 0 || sequence < 1 || (producerId != 0 && thread != producerId)) {
            invalid++;
            return;
        }
        producerId = thread;
        long index = sequence - 1;
        BitSet block = seen.computeIfAbsent(index / SEQUENCES_PER_BLOCK, ignored -> new BitSet());
        int bit = (int) (index % SEQUENCES_PER_BLOCK);
        if (block.get(bit)) {
            duplicates++;
            return;
        }
        block.set(bit);
        unique++;
        // File dates can go backwards when the device clock is adjusted.
        if (sequence < cursor.highestSequence) {
            outOfOrder++;
        }
        cursor.highestSequence = Math.max(cursor.highestSequence, sequence);
        highestSequence = Math.max(highestSequence, sequence);
    }

    static final class Report {
        static final Report EMPTY = new Report(0, 0, 0, 0, 0, 0);

        final long bytes;
        final long highestSequence;
        final long unique;
        final long duplicates;
        final long outOfOrder;
        final long invalid;

        private Report(long bytes, long highestSequence, long unique, long duplicates,
                       long outOfOrder, long invalid) {
            this.bytes = bytes;
            this.highestSequence = highestSequence;
            this.unique = unique;
            this.duplicates = duplicates;
            this.outOfOrder = outOfOrder;
            this.invalid = invalid;
        }

        long missing(long submitted, boolean finished) {
            return (finished ? Math.max(submitted, highestSequence) : highestSequence) - unique;
        }

        boolean isComplete(long submitted) {
            return submitted > 0 && unique == submitted && highestSequence == submitted
                    && duplicates == 0 && outOfOrder == 0 && invalid == 0;
        }
    }
}
