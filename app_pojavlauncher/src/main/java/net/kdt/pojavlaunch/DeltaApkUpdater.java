package net.kdt.pojavlaunch;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Small updates: builds the new APK from the APK that is installed right now, and downloads only
 * the parts that are different.
 *
 * Why: most of the 170+ MB of the app (Java runtimes, native libraries) does not change between two
 * versions. The release APK on GitHub is a normal ZIP file, and GitHub supports "Range" downloads,
 * so the phone can read the file list (the central directory) of the new APK, compare it with the
 * file list of its own APK, copy every part that is the same from its own APK, and download only
 * the rest (usually the code: classes.dex).
 *
 * The result is byte for byte the same file as the release APK, so its signature stays valid.
 * Nothing needs to be prepared on GitHub: it works with the normal APK of the release.
 * AppUpdater checks the result (signature) before installing, and uses the normal full download
 * when anything is wrong here, so a failure never blocks an update.
 *
 * This class has no Android dependency on purpose, so that it can be tested on a computer.
 */
final class DeltaApkUpdater {

    static final class Result {
        final boolean ok;
        final String message;
        final long downloadedBytes;
        final long totalBytes;

        Result(boolean ok, String message, long downloadedBytes, long totalBytes) {
            this.ok = ok;
            this.message = message;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
        }
    }

    private static final int PARALLEL_DOWNLOADS = 4;
    private static final int CHUNK_BYTES = 2 * 1024 * 1024;
    /** Entries bigger than this are matched even when their alignment padding changed. */
    private static final int BIG_ENTRY_BYTES = 64 * 1024;
    /** How much of an entry start is read to find where its data begins. */
    private static final int HEADER_GUESS_EXTRA = 4400;
    /** When more than this part of the APK would be downloaded anyway, the full download is better. */
    private static final double MAX_DOWNLOAD_FRACTION = 0.8;
    private static final int HTTP_TIMEOUT_MS = 20000;

    private DeltaApkUpdater() { }

    // ================================================================== public API

    /**
     * Builds the new APK in "out".
     *
     * @param localApk the APK that is installed now (ApplicationInfo.sourceDir)
     * @param url      download address of the new APK (the release asset)
     * @param out      where the new APK is written
     */
    static Result build(File localApk, String url, File out) {
        AtomicLong downloaded = new AtomicLong();
        long total = 0;
        try {
            Remote remote = new Remote(url);
            remote.resolve();
            total = remote.length();

            Layout remoteLayout = readLayout(remote);
            Layout localLayout;
            try (LocalSource local = new LocalSource(localApk)) {
                localLayout = readLayout(local);
                Plan plan = makePlan(remote, local, remoteLayout, localLayout, total);
                if (plan.downloadBytes > total * MAX_DOWNLOAD_FRACTION) {
                    return new Result(false, "too much is different (" + plan.downloadBytes + " of " + total
                            + " bytes), the full download is used", 0, total);
                }
                assemble(localApk, remote, plan, out, total, downloaded);
            }
            if (out.length() != total) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                return new Result(false, "the new file has the wrong size", downloaded.get(), total);
            }
            return new Result(true, "ok", downloaded.get(), total);
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            return new Result(false, t.getClass().getSimpleName() + ": " + t.getMessage(), downloaded.get(), total);
        }
    }

    // ================================================================== zip layout

    /** One file inside the zip (APK). */
    private static final class Entry {
        String name;
        long offset;        // where the local header starts
        long end;           // where the next entry (or the signing block) starts
        long csize;         // size of the stored data
        int nameLen;
        int flags;
        byte[] key;         // the central directory record without the offset: equal key = same file
        long dataStart = -1;
    }

    private static final class Layout {
        List<Entry> entries = new ArrayList<>();
        long blockStart;    // start of the APK signing block (or of the central directory)
    }

    private interface Source {
        long length();

        byte[] read(long position, int length) throws IOException;
    }

    private static int le16(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
    }

    private static long le32(byte[] b, int p) {
        return (b[p] & 0xFFL) | ((b[p + 1] & 0xFFL) << 8) | ((b[p + 2] & 0xFFL) << 16) | ((b[p + 3] & 0xFFL) << 24);
    }

    private static long le64(byte[] b, int p) {
        return le32(b, p) | (le32(b, p + 4) << 32);
    }

    private static final byte[] SIG_BLOCK_MAGIC = "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);

    private static Layout readLayout(Source source) throws IOException {
        long size = source.length();
        int tailLength = (int) Math.min(size, 65536 + 22);
        if (tailLength < 22) throw new IOException("not a zip file");
        byte[] tail = source.read(size - tailLength, tailLength);

        int eocd = -1;
        for (int i = tailLength - 22; i >= 0; i--) {
            if (le32(tail, i) == 0x06054b50L) {
                eocd = i;
                break;
            }
        }
        if (eocd < 0) throw new IOException("not a zip file (no end record)");
        int count = le16(tail, eocd + 10);
        long cdSize = le32(tail, eocd + 12);
        long cdOffset = le32(tail, eocd + 16);
        if (count == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            throw new IOException("zip64 is not supported");
        }
        if (cdOffset + cdSize > size || cdSize > Integer.MAX_VALUE) throw new IOException("bad central directory");
        byte[] cd = source.read(cdOffset, (int) cdSize);

        Layout layout = new Layout();
        layout.blockStart = cdOffset;
        if (cdOffset >= 32) {
            byte[] footer = source.read(cdOffset - 24, 24);
            boolean magic = true;
            for (int i = 0; i < 16; i++) if (footer[8 + i] != SIG_BLOCK_MAGIC[i]) magic = false;
            if (magic) {
                long start = cdOffset - le64(footer, 0) - 8;
                if (start >= 0 && start < cdOffset) layout.blockStart = start;
            }
        }

        int p = 0;
        for (int i = 0; i < count; i++) {
            if (p + 46 > cd.length || le32(cd, p) != 0x02014b50L) throw new IOException("bad central directory");
            int nameLen = le16(cd, p + 28);
            int extraLen = le16(cd, p + 30);
            int commentLen = le16(cd, p + 32);
            int length = 46 + nameLen + extraLen + commentLen;
            if (p + length > cd.length) throw new IOException("bad central directory");

            Entry entry = new Entry();
            entry.name = new String(cd, p + 46, nameLen, StandardCharsets.UTF_8);
            entry.offset = le32(cd, p + 42);
            entry.csize = le32(cd, p + 20);
            entry.nameLen = nameLen;
            entry.flags = le16(cd, p + 8);
            entry.key = Arrays.copyOfRange(cd, p, p + length);
            for (int k = 42; k < 46; k++) entry.key[k] = 0; // the offset is not part of the key
            layout.entries.add(entry);
            p += length;
        }
        Collections.sort(layout.entries, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return a.offset < b.offset ? -1 : (a.offset > b.offset ? 1 : 0);
            }
        });
        for (int i = 0; i < layout.entries.size(); i++) {
            Entry entry = layout.entries.get(i);
            entry.end = i + 1 < layout.entries.size() ? layout.entries.get(i + 1).offset : layout.blockStart;
            if (entry.end <= entry.offset) throw new IOException("bad entry order");
        }
        if (layout.entries.isEmpty()) throw new IOException("empty zip");
        return layout;
    }

    // ================================================================== the plan

    private static final class Copy {
        final long from, to, length;

        Copy(long from, long to, long length) {
            this.from = from;
            this.to = to;
            this.length = length;
        }
    }

    private static final class Range {
        long start, end; // end is exclusive

        Range(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }

    private static final class Known {
        final long start;
        final byte[] data;

        Known(long start, byte[] data) {
            this.start = start;
            this.data = data;
        }
    }

    private static final class Plan {
        final List<Copy> copies = new ArrayList<>();
        final List<Range> downloads = new ArrayList<>();
        final List<Known> known = new ArrayList<>();   // bytes that were already read while planning
        long downloadBytes;
        long coveredBytes;

        void download(long start, long end) {
            if (end <= start) return;
            if (!downloads.isEmpty() && downloads.get(downloads.size() - 1).end == start) {
                downloads.get(downloads.size() - 1).end = end;
            } else {
                downloads.add(new Range(start, end));
            }
        }
    }

    private static Plan makePlan(final Remote remote, LocalSource local, Layout remoteLayout, Layout localLayout,
                                 long total) throws Exception {
        Map<String, Entry> localByName = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        for (Entry entry : localLayout.entries) {
            if (localByName.put(entry.name, entry) != null) duplicates.add(entry.name);
        }

        // Pass 1: which entries are the same, and which of them need a look at their header
        List<Entry> needHeader = new ArrayList<>();
        Map<Entry, Entry> counterpart = new HashMap<>();
        for (Entry e : remoteLayout.entries) {
            Entry l = duplicates.contains(e.name) ? null : localByName.get(e.name);
            if (l == null || !Arrays.equals(l.key, e.key)) continue;
            counterpart.put(e, l);
            if ((e.end - e.offset) != (l.end - l.offset) && e.csize >= BIG_ENTRY_BYTES && (e.flags & 8) == 0) {
                needHeader.add(e); // same data, but the padding in front of it is different
            }
        }

        // Read the headers of those entries (a few KB each), in parallel
        final Map<Entry, byte[]> headers = new HashMap<>();
        if (!needHeader.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS);
            try {
                Map<Entry, Future<byte[]>> futures = new HashMap<>();
                for (final Entry e : needHeader) {
                    final int length = (int) Math.min(e.end - e.offset, 30 + e.nameLen + HEADER_GUESS_EXTRA);
                    futures.put(e, pool.submit(new Callable<byte[]>() {
                        @Override
                        public byte[] call() throws Exception {
                            return remote.read(e.offset, length);
                        }
                    }));
                }
                for (Map.Entry<Entry, Future<byte[]>> f : futures.entrySet()) {
                    headers.put(f.getKey(), f.getValue().get());
                }
            } finally {
                pool.shutdownNow();
            }
        }

        // Pass 2: the plan, in file order
        Plan plan = new Plan();
        long position = 0;
        for (Entry e : remoteLayout.entries) {
            if (e.offset > position) plan.download(position, e.offset); // should not happen: a gap
            Entry l = counterpart.get(e);
            long regionLength = e.end - e.offset;

            if (l != null && (l.end - l.offset) == regionLength) {
                plan.copies.add(new Copy(l.offset, e.offset, regionLength)); // the whole part is the same
            } else if (l != null && headers.containsKey(e) && matchBigEntry(plan, local, e, l, headers.get(e))) {
                // handled: the header is new, the data is copied
            } else {
                plan.download(e.offset, e.end);
            }
            position = e.end;
        }
        plan.download(position, total); // signing block, central directory, end record

        for (Range r : plan.downloads) plan.downloadBytes += r.end - r.start;
        for (Known k : plan.known) plan.coveredBytes += k.data.length;
        plan.coveredBytes += plan.downloadBytes;
        for (Copy c : plan.copies) plan.coveredBytes += c.length;
        if (plan.coveredBytes != total) throw new IOException("internal plan error");
        return plan;
    }

    /** The data of a big entry is the same, only the header (alignment padding) is different. */
    private static boolean matchBigEntry(Plan plan, LocalSource local, Entry e, Entry l, byte[] header)
            throws IOException {
        if (header.length < 30 || le32(header, 0) != 0x04034b50L || le16(header, 26) != e.nameLen) return false;
        int extra = le16(header, 28);
        int headerLength = 30 + e.nameLen + extra;
        if (headerLength > header.length || e.offset + headerLength + e.csize > e.end) return false;

        byte[] localHeader = local.read(l.offset, 30);
        if (le32(localHeader, 0) != 0x04034b50L) return false;
        long localDataStart = l.offset + 30 + l.nameLen + le16(localHeader, 28);
        if (localDataStart + l.csize > l.end) return false;

        plan.known.add(new Known(e.offset, Arrays.copyOf(header, headerLength)));
        plan.copies.add(new Copy(localDataStart, e.offset + headerLength, e.csize));
        plan.download(e.offset + headerLength + e.csize, e.end); // normally nothing
        return true;
    }

    // ================================================================== building the file

    private static void assemble(File localApk, Remote remote, Plan plan, File out, long total,
                                 AtomicLong downloaded) throws Exception {
        try (RandomAccessFile outFile = new RandomAccessFile(out, "rw");
             RandomAccessFile localFile = new RandomAccessFile(localApk, "r")) {
            outFile.setLength(total);
            final FileChannel outChannel = outFile.getChannel();
            FileChannel localChannel = localFile.getChannel();
            ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS);
            try {
                List<Future<Void>> futures = new ArrayList<>();
                for (Range range : plan.downloads) {
                    for (long start = range.start; start < range.end; start += CHUNK_BYTES) {
                        final long from = start;
                        final long to = Math.min(range.end, start + CHUNK_BYTES);
                        final Remote source = remote;
                        final AtomicLong counter = downloaded;
                        futures.add(pool.submit(new Callable<Void>() {
                            @Override
                            public Void call() throws Exception {
                                byte[] data = source.read(from, (int) (to - from));
                                writeFully(outChannel, data, from);
                                counter.addAndGet(data.length);
                                return null;
                            }
                        }));
                    }
                }
                for (Known known : plan.known) writeFully(outChannel, known.data, known.start);
                for (Copy copy : plan.copies) copyRange(localChannel, outChannel, copy);
                for (Future<Void> future : futures) {
                    try {
                        future.get();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        throw cause instanceof IOException ? (IOException) cause : new IOException(cause);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
            outChannel.force(false);
        }
        for (Known known : plan.known) downloaded.addAndGet(known.data.length); // headers read while planning
    }

    private static void writeFully(FileChannel channel, byte[] data, long position) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) position += channel.write(buffer, position);
    }

    private static void copyRange(FileChannel from, FileChannel to, Copy copy) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
        long done = 0;
        while (done < copy.length) {
            buffer.clear();
            if (copy.length - done < buffer.capacity()) buffer.limit((int) (copy.length - done));
            int read = from.read(buffer, copy.from + done);
            if (read < 0) throw new IOException("the installed APK is shorter than expected");
            buffer.flip();
            long position = copy.to + done;
            while (buffer.hasRemaining()) position += to.write(buffer, position);
            done += read;
        }
    }

    // ================================================================== reading

    private static final class LocalSource implements Source, Closeable {
        private final RandomAccessFile file;

        LocalSource(File apk) throws IOException {
            file = new RandomAccessFile(apk, "r");
        }

        @Override
        public long length() {
            try {
                return file.length();
            } catch (IOException e) {
                return 0;
            }
        }

        @Override
        public synchronized byte[] read(long position, int length) throws IOException {
            byte[] data = new byte[length];
            file.seek(position);
            file.readFully(data);
            return data;
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    /** The new APK on the server. Only "Range" requests are used. */
    private static final class Remote implements Source {
        private final String startUrl;
        private volatile String resolvedUrl;
        private volatile long total;

        Remote(String url) {
            this.startUrl = url;
        }

        @Override
        public long length() {
            return total;
        }

        private HttpURLConnection open(String address) throws IOException {
            HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
            connection.setUseCaches(false);
            connection.setConnectTimeout(HTTP_TIMEOUT_MS);
            connection.setReadTimeout(HTTP_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "Supersonic-Client-Updater");
            connection.setRequestProperty("Accept-Encoding", "identity");
            return connection;
        }

        /**
         * Follows the redirects of the release link by hand (GitHub sends the file from another
         * server with a temporary address) and reads the size of the file.
         */
        synchronized void resolve() throws IOException {
            String address = startUrl;
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection connection = open(address);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Range", "bytes=0-0");
                try {
                    int code = connection.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String location = connection.getHeaderField("Location");
                        if (location == null) throw new IOException("redirect without address");
                        address = new URL(new URL(address), location).toString();
                        continue;
                    }
                    if (code == 206) {
                        String range = connection.getHeaderField("Content-Range"); // bytes 0-0/12345
                        int slash = range == null ? -1 : range.lastIndexOf('/');
                        if (slash < 0) throw new IOException("no file size in the answer");
                        total = Long.parseLong(range.substring(slash + 1).trim());
                        resolvedUrl = address;
                        return;
                    }
                    if (code == 200) throw new IOException("the server does not support partial downloads");
                    throw new IOException("HTTP " + code);
                } finally {
                    connection.disconnect();
                }
            }
            throw new IOException("too many redirects");
        }

        @Override
        public byte[] read(long position, int length) throws IOException {
            IOException last = null;
            for (int attempt = 0; attempt < 4; attempt++) {
                try {
                    if (resolvedUrl == null) resolve();
                    return readOnce(position, length);
                } catch (IOException e) {
                    last = e;
                    resolvedUrl = null; // the temporary address may be too old: ask again
                    try {
                        Thread.sleep(600L * (attempt + 1));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
            }
            throw last;
        }

        private byte[] readOnce(long position, int length) throws IOException {
            HttpURLConnection connection = open(resolvedUrl);
            connection.setRequestProperty("Range", "bytes=" + position + "-" + (position + length - 1));
            try {
                int code = connection.getResponseCode();
                if (code != 206) throw new IOException("HTTP " + code);
                String range = connection.getHeaderField("Content-Range");
                if (range == null || !range.startsWith("bytes " + position + "-")) {
                    throw new IOException("the server answered with a different part");
                }
                byte[] data = new byte[length];
                try (InputStream in = connection.getInputStream()) {
                    new DataInputStream(in).readFully(data);
                }
                return data;
            } finally {
                connection.disconnect();
            }
        }
    }
}
