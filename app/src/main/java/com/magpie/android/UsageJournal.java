package com.magpie.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;

/** A single writer, held by GatewayMaintenance. All renames are within one Android filesystem. */
final class UsageJournal {
    private UsageJournal() {}

    interface Timestamp { long read(String line); }
    interface Sync { void directory(File dir) throws IOException; }
    interface Invalidate { void run() throws IOException; }

    private static final String MARK = ".usage-archive.pending";
    private static final String OLD = ".usage-archive.moved";
    private static final String KEEP = ".usage-archive.retained";
    private static final int MAGIC = 0x4d504101;
    private static final int MAX_LINE = 1024 * 1024;

    static final class Stats {
        long bytes, moved, kept, earliest;
        long partId; // the archive part just claimed (0 when nothing was archived)
        private final MessageDigest source = digest();
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static byte[] fingerprint(File file) throws IOException {
        MessageDigest md = digest();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) != -1) md.update(b, 0, n);
        }
        return md.digest();
    }

    private static void verify(File f, byte[] expected) throws IOException {
        if (!f.isFile() || !Arrays.equals(expected, fingerprint(f))) {
            throw new IOException("Usage transaction mismatch: " + f.getName());
        }
    }

    /** Preserve bytes (including CRLF, blank lines and partial last lines). Oversized lines
     * stay active instead of building an arbitrarily large string. Only explicit all-dates
     * deletion, never archiving or retention cleanup, also includes undated bytes. */
    private static Stats split(File input, File old, File keep, long cutoff, Timestamp parser,
                               boolean allDates) throws IOException {
        Stats stats = new Stats();
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(input), 65536);
             FileOutputStream outOld = old == null ? null : new FileOutputStream(old);
             FileOutputStream outKeep = keep == null ? null : new FileOutputStream(keep);
             BufferedOutputStream remove = old == null ? null : new BufferedOutputStream(outOld, 65536);
             BufferedOutputStream retain = keep == null ? null : new BufferedOutputStream(outKeep, 65536)) {
            ByteArrayOutputStream line = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[65536];
            boolean longLine = false;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted");
                if (keep != null) stats.source.update(buf, 0, n);
                if (allDates) {
                    if (remove != null) remove.write(buf, 0, n);
                    stats.bytes += n;
                    continue;
                }
                for (int start = 0; start < n;) {
                    int end = start;
                    while (end < n && buf[end] != '\n') end++;
                    boolean complete = end < n;
                    int count = end - start + (complete ? 1 : 0);
                    if (longLine || line.size() + count > MAX_LINE) {
                        if (retain != null) {
                            line.writeTo(retain);
                            retain.write(buf, start, count);
                        }
                        line.reset();
                        longLine = !complete;
                        if (complete) stats.kept++;
                    } else {
                        line.write(buf, start, count);
                        if (complete) {
                            String text = line.toString(StandardCharsets.UTF_8.name());
                            long ts = text.indexOf('\ufffd') < 0 ? parser.read(text) : 0;
                            if (ts > 0 && (stats.earliest == 0 || ts < stats.earliest)) stats.earliest = ts;
                            if (ts > 0 && ts < cutoff) {
                                if (remove != null) line.writeTo(remove);
                                stats.bytes += line.size();
                                stats.moved++;
                            } else {
                                if (retain != null) line.writeTo(retain);
                                stats.kept++;
                            }
                            line.reset();
                        }
                    }
                    start += count;
                }
            }
            if (longLine || line.size() > 0) {
                if (retain != null) line.writeTo(retain);
                stats.kept++;
            }
            if (remove != null) { remove.flush(); outOld.getFD().sync(); }
            if (retain != null) { retain.flush(); outKeep.getFD().sync(); }
        }
        return stats;
    }

    static Stats estimate(File input, long cutoff, Timestamp parser) throws IOException {
        return split(input, null, null, cutoff, parser, false);
    }

    /** Never truncate the original to create a replacement; POSIX rename(2) replaces atomically. */
    private static void move(File src, File dst) throws IOException {
        if (!src.renameTo(dst)) throw new IOException("Cannot publish " + dst.getName());
    }

    private static void discard(File file) throws IOException {
        if (file.exists() && (!file.isFile() || !file.delete())) throw new IOException("Cannot remove " + file.getName());
    }

    static boolean pending(File data) { return new File(data, MARK).exists(); }

    static long partNumber(String name) {
        if (!name.startsWith("usage-")) return 0;
        int suffix = name.endsWith(".jsonl.gz") ? 9 : name.endsWith(".jsonl") ? 6 : 0;
        if (suffix == 0 || name.length() <= 6 + suffix) return 0;
        try { return Long.parseLong(name.substring(6, name.length() - suffix)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static File part(File dir, long id) {
        return new File(dir, String.format(Locale.US, "usage-%06d.jsonl", id));
    }

    /** Before publishing the intent only disposable staging files exist. After publication,
     * keep all evidence on any error: startup will either finish exactly once or refuse. */
    static Stats archive(File data, long cutoff, Timestamp parser, Sync sync, Invalidate invalidate)
            throws IOException {
        recover(data, sync, invalidate);
        File dir = new File(data, "usage-archive");
        if (!dir.isDirectory() && !dir.mkdir()) throw new IOException("Cannot create archive");
        File[] parts = dir.listFiles();
        if (parts == null) throw new IOException("Cannot list archive");
        long highest = 0;
        for (File f : parts) highest = Math.max(highest, partNumber(f.getName()));
        if (highest == Long.MAX_VALUE) throw new IOException("Archive index exhausted");
        File old = new File(data, OLD), keep = new File(data, KEEP);
        File temp = new File(data, MARK + ".tmp");
        File active = new File(data, "usage.jsonl");
        try {
            Stats result = split(active, old, keep, cutoff, parser, false);
            if (result.bytes == 0) return result;
            long partId = highest + 1;
            try (FileOutputStream out = new FileOutputStream(temp);
                 DataOutputStream intent = new DataOutputStream(out)) {
                intent.writeInt(MAGIC);
                intent.writeLong(partId);
                intent.write(result.source.digest());
                intent.write(fingerprint(old));
                intent.write(fingerprint(keep));
                intent.flush();
                out.getFD().sync();
            }
            sync.directory(data);
            move(temp, new File(data, MARK));
            sync.directory(data);
            recover(data, sync, invalidate);
            result.partId = partId;
            return result;
        } finally {
            if (!pending(data)) { discard(old); discard(keep); discard(temp); }
        }
    }

    /** Count non-empty lines and how many carry a parseable usage timestamp ("t" field). */
    static int[] timeScan(File f) throws IOException {
        int total = 0, timed = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                total++;
                if (CacheCleaner.parseLineTime(line) > 0) timed++;
            }
        }
        return new int[]{total, timed};
    }

    static void recover(File data, Sync sync, Invalidate invalidate) throws IOException {
        if (!pending(data)) return;
        File marker = new File(data, MARK);
        long id;
        byte[] source = new byte[32], moved = new byte[32], retained = new byte[32];
        try (DataInputStream in = new DataInputStream(new FileInputStream(marker))) {
            if (in.readInt() != MAGIC || (id = in.readLong()) <= 0) throw new IOException("Bad archive intent");
            in.readFully(source); in.readFully(moved); in.readFully(retained);
            if (in.read() != -1) throw new IOException("Invalid archive intent length");
        }
        File dir = new File(data, "usage-archive");
        File target = part(dir, id);
        File old = new File(data, OLD), keep = new File(data, KEEP);
        File active = new File(data, "usage.jsonl");
        if (old.exists() == target.exists() || (old.exists() && !keep.exists())
                || new File(dir, target.getName() + ".gz").exists()) {
            throw new IOException("Ambiguous archive state");
        }
        verify(old.exists() ? old : target, moved);
        if (keep.exists()) verify(keep, retained);
        verify(active, keep.exists() ? source : retained);
        if (old.exists()) move(old, target);
        sync.directory(dir);
        sync.directory(data);
        if (keep.exists()) move(keep, active);
        sync.directory(data);
        invalidate.run();
        discard(marker);
        sync.directory(data);
    }

    /** A backup, if requested, must be fully published before replacing the active log. */
    static long trim(File active, long cutoff, boolean allDates, Timestamp parser, File backup,
                     Sync sync) throws IOException {
        File dir = active.getParentFile();
        File keep = File.createTempFile(".usage-trim-", ".tmp", dir);
        File old = null;
        try {
            if (backup != null) old = File.createTempFile(".usage-backup-", ".tmp", backup.getParentFile());
            Stats result = split(active, old, keep, cutoff, parser, allDates);
            if (result.bytes == 0) return 0;
            if (backup != null) {
                if (backup.exists()) throw new IOException("Backup already exists");
                move(old, backup);
                sync.directory(backup.getParentFile());
            }
            verify(active, result.source.digest());
            move(keep, active);
            sync.directory(dir);
            return result.bytes;
        } finally {
            discard(keep);
            if (old != null) discard(old);
        }
    }
}
