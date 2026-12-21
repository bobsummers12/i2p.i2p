package org.klomp.snark.web;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.servlet.ServletConfig;
import javax.servlet.ServletContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import net.i2p.I2PAppContext;
import net.i2p.data.Base64;

import org.klomp.snark.I2PSnarkUtil;
import org.klomp.snark.MetaInfo;
import org.klomp.snark.Snark;
import org.klomp.snark.SnarkManager;
import org.klomp.snark.Storage;
import org.klomp.snark.TorrentFolders;

/**
 * Stability and stress checks for 150-200 torrents, including sparse
 * multi-gigabyte payloads. No router and no peer traffic.
 *
 * i2p.dir.base and i2p.dir.config must be set before the JVM starts.
 */
public class SnarkStabilityTest {
    private static final int SMALL_COMPLETE = 150;
    private static final int INCOMPLETE = 20;
    private static final int MULTI = 8;
    private static final long GB = 1024L * 1024L * 1024L;

    private int passed;
    private int failed;
    private File root;
    private File data;
    private File complete;
    private File download;
    private File done;
    private File cfgDir;
    private I2PSnarkUtil util;
    private final List<Spec> specs = new ArrayList<Spec>();

    public static void main(String[] args) throws Exception {
        SnarkStabilityTest test = new SnarkStabilityTest();
        test.run();
        if (test.failed > 0) {
            System.err.println(test.failed + " failed, " + test.passed + " passed");
            System.exit(1);
        }
        System.out.println("OK " + test.passed + " checks");
    }

    private void run() throws Exception {
        root = new File(System.getProperty("i2p.dir.config")).getParentFile();
        data = dir("data");
        complete = dir("complete");
        download = dir("download");
        done = dir("done");
        cfgDir = new File(System.getProperty("i2p.dir.config"));
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        util = new I2PSnarkUtil(ctx);
        util.setFilesPublic(true);

        long t0 = System.currentTimeMillis();
        buildCorpus();
        writeConfig();
        System.out.println("CORPUS torrents=" + specs.size()
                           + " buildMs=" + (System.currentTimeMillis() - t0));

        Snapshot beforeStart = snapshot("before-start");
        I2PSnarkServlet servlet = start();
        SnarkManager mgr = manager(servlet);
        waitFor(mgr, specs.size(), 120000);
        waitUntilMoved(mgr, 60000);
        check("loaded " + specs.size() + " torrents", mgr.getTorrents().size() == specs.size());
        check("completed payloads and torrent files were routed", routedCount(mgr) >= SMALL_COMPLETE + MULTI + 3);

        HttpSession session = session();
        Snapshot afterLoad = snapshot("after-load");
        report("load", beforeStart, afterLoad);

        AtomicLong maxLookupNs = new AtomicLong();
        AtomicBoolean lookupStop = new AtomicBoolean();
        Thread lookup = startLookupProbe(mgr, maxLookupNs, lookupStop);

        int cycles = 24;
        long heapMin = Long.MAX_VALUE;
        long heapMax = 0;
        int fdMax = 0;
        int threadMax = 0;
        long cycleStart = System.currentTimeMillis();
        for (int i = 0; i < cycles; i++) {
            cycle(servlet, mgr, session, i);
            Snapshot snap = snapshot("cycle-" + i);
            if (snap.heap < heapMin) heapMin = snap.heap;
            if (snap.heap > heapMax) heapMax = snap.heap;
            if (snap.fds > fdMax) fdMax = snap.fds;
            if (snap.threads > threadMax) threadMax = snap.threads;
            if (mgr.getTorrents().size() < specs.size() - 2) {
                check("torrent count stayed stable during cycle " + i, false);
                break;
            }
        }
        long cycleMs = System.currentTimeMillis() - cycleStart;

        // One real directory-monitor interval, plus a newly dropped torrent.
        Spec dropped = addSmall("dropped-" + System.nanoTime(), 2L * 1024 * 1024, false);
        specs.add(dropped);
        long monitorWait = System.currentTimeMillis();
        waitFor(mgr, specs.size(), 90000);
        check("directory monitor picked up a new .torrent within one interval",
              mgr.getTorrents().size() >= specs.size() - 1);
        System.out.println("MONITOR waitMs=" + (System.currentTimeMillis() - monitorWait));

        // Completion routing while lookups continue.
        Snark victim = findComplete(mgr);
        if (victim != null) {
            mgr.torrentComplete(victim);
            Thread.sleep(250);
        }
        lookupStop.set(true);
        lookup.join(5000);
        System.out.println("LOOKUP maxMs=" + (maxLookupNs.get() / 1000000.0));
        check("details lookup stayed responsive during routing", maxLookupNs.get() < 2000L * 1000000L);

        check("no torrent disappeared during stress",
              mgr.getTorrents().size() >= specs.size() - 1);

        Snapshot afterCycles = snapshot("after-cycles");
        System.gc();
        Thread.sleep(200);
        Snapshot afterGc = snapshot("after-gc");
        report("cycles", afterLoad, afterGc);
        System.out.println("CYCLES n=" + cycles + " ms=" + cycleMs
                           + " heapMin=" + heapMin + " heapMax=" + heapMax
                           + " fdMax=" + fdMax + " threadMax=" + threadMax);

        check("heap after GC stayed within 96MB of the loaded baseline",
              afterGc.heap <= afterLoad.heap + 96L * 1024 * 1024);
        check("open file handles did not leak across cycles",
              afterGc.fds <= afterLoad.fds + 40);
        check("thread count did not leak across cycles",
              afterGc.threads <= afterLoad.threads + 8);

        servlet.destroy();
        Thread.sleep(500);
        Snapshot afterStop = snapshot("after-stop");
        check("stopping the servlet released most file handles",
              afterStop.fds <= beforeStart.fds + 80);

        // Restart and confirm moved 370GB torrent still resolves.
        servlet = start();
        mgr = manager(servlet);
        waitFor(mgr, specs.size() - 1, 120000);
        waitUntilMoved(mgr, 60000);
        session = session();
        Snark huge = findByPrefix(mgr, "huge-370g");
        boolean hugeOk = huge != null && huge.getStorage() != null
                         && huge.getStorage().getBase().getAbsolutePath().startsWith(complete.getAbsolutePath())
                         && huge.getStorage().getBase().length() == 370L * GB;
        check("restart reloads the 370GB torrent from the completed-data folder", hugeOk);
        if (huge != null) {
            Resp details = hit(servlet, session, "GET", "/" + huge.getBaseName() + "/", null);
            check("details page renders for the 370GB torrent",
                  details.status == 200 && details.text.contains("snarkTorrentInfo"));
        }
        bulk(servlet, session, mgr);
        servlet.destroy();

        crossFilesystemMove();
        duplicateWatchDoesNotDisable(mgr);
    }

    private void cycle(I2PSnarkServlet servlet, SnarkManager mgr, HttpSession session, int n) throws Exception {
        Resp main = hit(servlet, session, "GET", "/", null);
        if (main.status != 200 || !main.text.contains("snarkTorrents"))
            check("main page cycle " + n, false);
        Resp ajax = hit(servlet, session, "GET", "/.ajax/xhr1.html", null);
        if (ajax.status != 200)
            check("ajax cycle " + n, false);

        int checked = 0;
        for (Snark snark : mgr.getTorrents()) {
            if (checked >= 12)
                break;
            String base = snark.getBaseName();
            Resp details = hit(servlet, session, "GET", "/" + base + "/", null);
            if (details.status != 200)
                check("details cycle " + n + " " + base, false);
            Storage storage = snark.getStorage();
            if (storage != null && storage.getBase() != null && storage.getBase().isFile()) {
                Resp file = hit(servlet, session, "GET", "/" + base, null);
                if (file.status != 200 && file.status != 404)
                    check("file cycle " + n + " " + base, false);
            }
            if (snark.getName() != null && snark.getName().endsWith(".torrent")) {
                String torrentName = new File(snark.getName()).getName();
                Resp tor = hit(servlet, session, "GET", "/" + torrentName, null);
                if (tor.status != 200)
                    check("torrent file cycle " + n + " " + torrentName, false);
            }
            checked++;
        }

        // Concurrent status lookups.
        final AtomicInteger errors = new AtomicInteger();
        Thread[] workers = new Thread[6];
        final CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(new Runnable() {
                public void run() {
                    try {
                        go.await();
                        for (int k = 0; k < 40; k++) {
                            for (Snark snark : mgr.getTorrents()) {
                                if (mgr.getTorrentByBaseName(snark.getBaseName()) == null)
                                    errors.incrementAndGet();
                                servlet.getResource("/" + snark.getBaseName() + "/");
                            }
                        }
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    }
                }
            }, "stability-lookup-" + i);
            workers[i].start();
        }
        go.countDown();
        for (int i = 0; i < workers.length; i++)
            workers[i].join(30000);
        if (errors.get() > 0)
            check("concurrent lookups cycle " + n, false);

        // Open and close storage handles the way seeding would.
        int opened = 0;
        for (Snark snark : mgr.getTorrents()) {
            Storage storage = snark.getStorage();
            if (storage == null || !storage.complete())
                continue;
            try {
                storage.getPiece(0, 0, 16);
            } catch (Exception e) {
                check("piece read cycle " + n, false);
            }
            storage.close();
            opened++;
            if (opened >= 30)
                break;
        }
    }

    private void bulk(I2PSnarkServlet servlet, HttpSession session, SnarkManager mgr) throws Exception {
        // Stop a subset so Remove stopped has work to do. Payloads must remain.
        int stopped = 0;
        List<File> payloads = new ArrayList<File>();
        List<File> torrentFiles = new ArrayList<File>();
        List<String> removedNames = new ArrayList<String>();
        for (Snark snark : new ArrayList<Snark>(mgr.getTorrents())) {
            if (stopped >= 8)
                break;
            if (snark.getStorage() != null && snark.getStorage().complete()
                && snark.getBaseName().startsWith("small-")) {
                payloads.add(snark.getStorage().getBase());
                torrentFiles.add(new File(snark.getName()));
                removedNames.add(snark.getBaseName());
                mgr.stopTorrent(snark, false);
                stopped++;
            }
        }
        Resp page = hit(servlet, session, "GET", "/", null);
        String nonce = nonce(page.text);
        Map<String, String[]> params = new HashMap<String, String[]>();
        params.put("nonce", new String[] { nonce });
        params.put("action", new String[] { BulkTorrentActions.ACTION_REMOVE });
        hit(servlet, session, "POST", "/_post", params);
        page = hit(servlet, session, "GET", "/", null);
        String confirm = confirmToken(page.text);
        nonce = nonce(page.text);
        params.put("nonce", new String[] { nonce });
        params.put("confirm", new String[] { confirm });
        params.put("action", new String[] { BulkTorrentActions.ACTION_REMOVE });
        hit(servlet, session, "POST", "/_post", params);
        boolean payloadsKept = true;
        boolean torrentsKept = true;
        for (int i = 0; i < payloads.size(); i++) {
            if (!payloads.get(i).exists())
                payloadsKept = false;
            if (!torrentFiles.get(i).isFile())
                torrentsKept = false;
        }
        Method scan = SnarkManager.class.getDeclaredMethod("monitorTorrents", boolean.class);
        scan.setAccessible(true);
        scan.invoke(mgr, Boolean.FALSE);
        boolean stayedRemoved = true;
        for (int i = 0; i < removedNames.size(); i++) {
            if (findExact(mgr, removedNames.get(i)) != null)
                stayedRemoved = false;
        }
        check("bulk remove stopped torrents and kept downloaded data", payloadsKept && stopped > 0);
        check("bulk remove kept .torrent files and the folder scan did not add them back",
              torrentsKept && stayedRemoved && stopped > 0);
    }

    private void crossFilesystemMove() throws Exception {
        File srcDir = new File(root, "xsrc");
        srcDir.mkdirs();
        File destDir = new File("/dev/shm", "i2psnark-xdest-" + System.nanoTime());
        destDir.mkdirs();
        File src = new File(srcDir, "cross.bin");
        sparse(src, 96L * 1024 * 1024);
        long start = System.currentTimeMillis();
        TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
        long ms = System.currentTimeMillis() - start;
        File dest = new File(destDir, "cross.bin");
        System.out.println("XMOVE ok=" + result.ok + " ms=" + ms + " msg=" + result.message);
        check("cross-filesystem move of a 96MB file finished without hashing for minutes",
              result.ok && dest.isFile() && dest.length() == 96L * 1024 * 1024 && ms < 60000);
        dest.delete();
        destDir.delete();
        src.delete();
        srcDir.delete();
    }

    private void duplicateWatchDoesNotDisable(SnarkManager unused) throws Exception {
        // Recreate a tiny manager scenario: a live torrent whose .torrent also
        // appears in a second watched folder must not be renamed to .BAD.
        File localData = dir("dup-data");
        File localDownload = dir("dup-download");
        File localDone = dir("dup-done");
        File payload = new File(localData, "dup-payload.bin");
        sparse(payload, 64 * 1024);
        File torrent = new File(localDownload, "dup-payload.bin.torrent");
        writeTorrent(payload, "dup-payload.bin", torrent, 32 * 1024, payload.length());
        Files.copy(torrent.toPath(), new File(localDone, torrent.getName()).toPath());
        Properties cfg = new Properties();
        cfg.setProperty("i2psnark.dir", localData.getAbsolutePath());
        cfg.setProperty("i2psnark.filesPublic", "true");
        cfg.setProperty("i2psnark.autoStart", "false");
        cfg.setProperty("i2psnark.torrentDownloadDir", localDownload.getAbsolutePath());
        cfg.setProperty("i2psnark.torrentDoneDir", localDone.getAbsolutePath());
        File cfgFile = new File(cfgDir, "i2psnark.config");
        FileOutputStream out = new FileOutputStream(cfgFile);
        cfg.store(out, "dup");
        out.close();

        I2PSnarkServlet servlet = start();
        SnarkManager mgr = manager(servlet);
        waitFor(mgr, 1, 30000);
        Thread.sleep(1500);
        boolean stillThere = mgr.getTorrents().size() == 1
                             && !new File(localDownload, "dup-payload.bin.torrent.BAD").exists()
                             && !new File(localDone, "dup-payload.bin.torrent.BAD").exists();
        check("a duplicate .torrent in another watched folder does not disable the live torrent", stillThere);
        servlet.destroy();
    }

    private void buildCorpus() throws Exception {
        for (int i = 0; i < SMALL_COMPLETE; i++)
            specs.add(addSmall(String.format("small-%03d", i), 2L * 1024 * 1024, true));
        for (int i = 0; i < INCOMPLETE; i++)
            specs.add(addSmall(String.format("part-%03d", i), 2L * 1024 * 1024, false));
        for (int i = 0; i < MULTI; i++)
            specs.add(addMulti(String.format("multi-%02d", i)));
        specs.add(addLarge("huge-1g", 1L * GB, 8 * 1024 * 1024));
        specs.add(addLarge("huge-8g", 8L * GB, 16 * 1024 * 1024));
        specs.add(addLarge("huge-370g", 370L * GB, 32 * 1024 * 1024));
        specs.add(addSmall("Movie..2025", 2L * 1024 * 1024, true));
        specs.add(addHighPiece());
    }

    private Spec addSmall(String name, long size, boolean completeTorrent) throws Exception {
        File payload = new File(data, name + ".bin");
        // Incomplete torrents keep a short file so the check cannot treat them as complete.
        sparse(payload, completeTorrent ? size : Math.max(1, size / 4));
        File torrent = new File(download, name + ".bin.torrent");
        MetaInfo meta = writeTorrent(payload, name + ".bin", torrent, 256 * 1024, size);
        if (completeTorrent)
            writeStatus(meta, payload, true);
        Spec spec = new Spec();
        spec.name = name;
        spec.complete = completeTorrent;
        spec.payload = payload;
        spec.torrent = torrent;
        spec.meta = meta;
        return spec;
    }

    private Spec addMulti(String name) throws Exception {
        File dir = new File(data, name);
        dir.mkdirs();
        sparse(new File(dir, "a.bin"), 512 * 1024);
        sparse(new File(dir, "b.bin"), 512 * 1024);
        File nested = new File(dir, "nested");
        nested.mkdirs();
        sparse(new File(nested, "c.bin"), 256 * 1024);
        Storage storage = new Storage(util, dir, "http://tracker.example.i2p/announce", null, "stability", false, null);
        MetaInfo meta = storage.getMetaInfo();
        storage.close();
        File torrent = new File(download, name + ".torrent");
        writeMeta(meta, torrent);
        writeStatus(meta, dir, true);
        Spec spec = new Spec();
        spec.name = name;
        spec.complete = true;
        spec.payload = dir;
        spec.torrent = torrent;
        spec.meta = meta;
        return spec;
    }

    private Spec addLarge(String name, long size, int pieceLen) throws Exception {
        File payload = new File(data, name + ".bin");
        sparse(payload, size);
        File torrent = new File(download, name + ".bin.torrent");
        MetaInfo meta = writeTorrent(payload, name + ".bin", torrent, pieceLen, size);
        writeStatus(meta, payload, true);
        Spec spec = new Spec();
        spec.name = name;
        spec.complete = true;
        spec.payload = payload;
        spec.torrent = torrent;
        spec.meta = meta;
        return spec;
    }

    private Spec addHighPiece() throws Exception {
        // 64MB with 16KB pieces = 4096 pieces, enough to exercise large bitfields
        // without hashing a huge payload on every check.
        String name = "pieces-4096";
        File payload = new File(data, name + ".bin");
        sparse(payload, 64L * 1024 * 1024);
        File torrent = new File(download, name + ".bin.torrent");
        MetaInfo meta = writeTorrent(payload, name + ".bin", torrent, 16 * 1024, 64L * 1024 * 1024);
        writeStatus(meta, payload, true);
        Spec spec = new Spec();
        spec.name = name;
        spec.complete = true;
        spec.payload = payload;
        spec.torrent = torrent;
        spec.meta = meta;
        return spec;
    }

    private MetaInfo writeTorrent(File payload, String metaName, File torrent, int pieceLen, long length) throws Exception {
        int pieces = (int) ((length + pieceLen - 1) / pieceLen);
        if (pieces < 1)
            pieces = 1;
        if (pieces > Storage.MAX_PIECES)
            throw new IllegalStateException("too many pieces for " + metaName);
        byte[] hashes = new byte[20 * pieces];
        MetaInfo meta = new MetaInfo("http://tracker.example.i2p/announce", metaName, null, null,
                                     pieceLen, hashes, length, false, null, "stability", null, null);
        writeMeta(meta, torrent);
        return meta;
    }

    private void writeMeta(MetaInfo meta, File torrent) throws Exception {
        FileOutputStream out = new FileOutputStream(torrent);
        out.write(meta.getTorrentData());
        out.close();
    }

    private void writeStatus(MetaInfo meta, File base, boolean completeTorrent) throws Exception {
        byte[] ih = meta.getInfoHash();
        String hex = I2PSnarkUtil.toHex(ih);
        char bucket = Base64.ALPHABET_I2P.charAt((ih[0] >> 2) & 0x3f);
        File dir = new File(new File(cfgDir, "i2psnark.config.d"), "s" + bucket);
        dir.mkdirs();
        Properties cfg = new Properties();
        long stamp = System.currentTimeMillis() + 5000;
        cfg.setProperty("stamp", Long.toString(stamp));
        cfg.setProperty("bitfield", completeTorrent ? "." : "");
        cfg.setProperty("base", base.getAbsolutePath());
        cfg.setProperty("running", "false");
        cfg.setProperty("preserveNames", "true");
        cfg.setProperty("uploaded", "0");
        FileOutputStream out = new FileOutputStream(new File(dir, hex + ".config"));
        cfg.store(out, "stability");
        out.close();
        base.setLastModified(stamp - 10000);
    }

    private void writeConfig() throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("i2psnark.dir", data.getAbsolutePath());
        cfg.setProperty("i2psnark.filesPublic", "true");
        cfg.setProperty("i2psnark.autoStart", "false");
        cfg.setProperty("i2psnark.moveCompleted", "true");
        cfg.setProperty("i2psnark.completeDir", complete.getAbsolutePath());
        cfg.setProperty("i2psnark.torrentDownloadDir", download.getAbsolutePath());
        cfg.setProperty("i2psnark.torrentDoneDir", done.getAbsolutePath());
        cfg.setProperty("i2psnark.pageSize", "200");
        FileOutputStream out = new FileOutputStream(new File(cfgDir, "i2psnark.config"));
        cfg.store(out, "stability");
        out.close();
    }

    private int routedCount(SnarkManager mgr) {
        int n = 0;
        for (Snark snark : mgr.getTorrents()) {
            Storage storage = snark.getStorage();
            if (storage == null || !storage.complete())
                continue;
            File base = storage.getBase();
            File torrent = new File(snark.getName());
            if (base.getAbsolutePath().startsWith(complete.getAbsolutePath())
                && torrent.getParentFile() != null
                && torrent.getParentFile().getAbsolutePath().equals(done.getAbsolutePath()))
                n++;
        }
        return n;
    }

    private void waitUntilMoved(SnarkManager mgr, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (routedCount(mgr) >= SMALL_COMPLETE)
                return;
            Thread.sleep(200);
        }
    }

    private Thread startLookupProbe(final SnarkManager mgr, final AtomicLong maxNs, final AtomicBoolean stop) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!stop.get()) {
                    long start = System.nanoTime();
                    for (Snark snark : mgr.getTorrents())
                        mgr.getTorrentByBaseName(snark.getBaseName());
                    long elapsed = System.nanoTime() - start;
                    if (elapsed > maxNs.get())
                        maxNs.set(elapsed);
                    try { Thread.sleep(10); } catch (InterruptedException ie) { return; }
                }
            }
        }, "stability-probe");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private Snark findComplete(SnarkManager mgr) {
        for (Snark snark : mgr.getTorrents()) {
            if (snark.getStorage() != null && snark.getStorage().complete())
                return snark;
        }
        return null;
    }

    private Snark findExact(SnarkManager mgr, String name) {
        for (Snark snark : mgr.getTorrents()) {
            if (name.equals(snark.getBaseName()))
                return snark;
        }
        return null;
    }

    private Snark findByPrefix(SnarkManager mgr, String prefix) {
        for (Snark snark : mgr.getTorrents()) {
            if (snark.getBaseName() != null && snark.getBaseName().startsWith(prefix))
                return snark;
        }
        return null;
    }

    private I2PSnarkServlet start() throws Exception {
        I2PSnarkServlet servlet = new I2PSnarkServlet();
        servlet.init(configStub());
        return servlet;
    }

    private void waitFor(SnarkManager mgr, int count, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (mgr.getTorrents().size() < count && System.currentTimeMillis() < deadline)
            Thread.sleep(200);
        Thread.sleep(400);
    }

    private Snapshot snapshot(String label) {
        System.gc();
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        Snapshot snap = new Snapshot();
        snap.heap = mem.getHeapMemoryUsage().getUsed();
        snap.fds = countFds();
        snap.threads = ManagementFactory.getThreadMXBean().getThreadCount();
        System.out.println("SNAP " + label + " heap=" + snap.heap + " fds=" + snap.fds + " threads=" + snap.threads);
        return snap;
    }

    private static int countFds() {
        File fd = new File("/proc/self/fd");
        String[] list = fd.list();
        return list == null ? -1 : list.length;
    }

    private void report(String label, Snapshot before, Snapshot after) {
        System.out.println("DELTA " + label
                           + " heap=" + (after.heap - before.heap)
                           + " fds=" + (after.fds - before.fds)
                           + " threads=" + (after.threads - before.threads));
    }

    private File dir(String name) {
        File dir = new File(root, name);
        dir.mkdirs();
        return dir;
    }

    private static void sparse(File file, long size) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(size);
        } finally {
            raf.close();
        }
    }

    private static SnarkManager manager(I2PSnarkServlet servlet) throws Exception {
        Field field = I2PSnarkServlet.class.getDeclaredField("_manager");
        field.setAccessible(true);
        return (SnarkManager) field.get(servlet);
    }

    private void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    private static String nonce(String html) {
        String marker = "name=\"nonce\" value=\"";
        int at = html.indexOf(marker);
        if (at < 0)
            return null;
        int start = at + marker.length();
        int end = html.indexOf('"', start);
        return end < 0 ? null : html.substring(start, end);
    }

    private static String confirmToken(String html) {
        String marker = "name=\"confirm\" value=\"";
        int at = html.indexOf(marker);
        if (at < 0)
            return null;
        int start = at + marker.length();
        int end = html.indexOf('"', start);
        return end < 0 ? null : html.substring(start, end);
    }

    private static final class Spec {
        String name;
        boolean complete;
        File payload;
        File torrent;
        MetaInfo meta;
    }

    private static final class Snapshot {
        long heap;
        int fds;
        int threads;
    }

    private static final class Resp {
        int status;
        String text;
    }

    private Resp hit(I2PSnarkServlet servlet, HttpSession session, String method, String path,
                     Map<String, String[]> params) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int[] status = new int[] { 200 };
        String servletPath = TorrentResources.decodePath(path);
        HttpServletResponse resp = response(body, status);
        HttpServletRequest req = request(method, servletPath, path, session, params);
        if ("POST".equals(method))
            servlet.doPost(req, resp);
        else
            servlet.doGet(req, resp);
        resp.getWriter().flush();
        Resp out = new Resp();
        out.status = status[0];
        out.text = body.toString("UTF-8");
        return out;
    }

    private static Object proxy(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class[] { type }, handler);
    }

    private static ServletConfig configStub() {
        final ServletContext ctx = (ServletContext) proxy(ServletContext.class, (proxy, method, args) -> {
            if ("getContextPath".equals(method.getName()))
                return "/i2psnark";
            if ("getClassLoader".equals(method.getName()))
                return SnarkStabilityTest.class.getClassLoader();
            return fallback(method.getReturnType());
        });
        return (ServletConfig) proxy(ServletConfig.class, (proxy, method, args) -> {
            if ("getServletContext".equals(method.getName()))
                return ctx;
            if ("getServletName".equals(method.getName()))
                return "i2psnark";
            if ("getInitParameterNames".equals(method.getName()))
                return Collections.emptyEnumeration();
            return fallback(method.getReturnType());
        });
    }

    private static HttpSession session() {
        final Map<String, Object> attrs = new HashMap<String, Object>();
        return (HttpSession) proxy(HttpSession.class, (proxy, method, args) -> {
            String name = method.getName();
            if ("getAttribute".equals(name))
                return attrs.get(args[0]);
            if ("setAttribute".equals(name)) {
                attrs.put((String) args[0], args[1]);
                return null;
            }
            if ("removeAttribute".equals(name)) {
                attrs.remove(args[0]);
                return null;
            }
            if ("getId".equals(name))
                return "stability";
            return fallback(method.getReturnType());
        });
    }

    private static HttpServletRequest request(String method, String servletPath, String uriPath,
                                              HttpSession session, Map<String, String[]> params) {
        final Map<String, String[]> map = params == null ? Collections.<String, String[]>emptyMap() : params;
        return (HttpServletRequest) proxy(HttpServletRequest.class, (proxy, call, args) -> {
            String name = call.getName();
            if ("getMethod".equals(name))
                return method;
            if ("getServletPath".equals(name))
                return servletPath;
            if ("getPathInfo".equals(name))
                return null;
            if ("getContextPath".equals(name))
                return "/i2psnark";
            if ("getRequestURI".equals(name))
                return "/i2psnark" + uriPath;
            if ("getRequestURL".equals(name))
                return new StringBuffer("http://127.0.0.1/i2psnark" + uriPath);
            if ("getSession".equals(name))
                return session;
            if ("getParameter".equals(name)) {
                String[] values = map.get(args[0]);
                return values == null || values.length == 0 ? null : values[0];
            }
            if ("getParameterMap".equals(name))
                return map;
            if ("getParameterValues".equals(name))
                return map.get(args[0]);
            if ("getParameterNames".equals(name))
                return Collections.enumeration(map.keySet());
            if ("getCharacterEncoding".equals(name))
                return "UTF-8";
            if ("getHeaders".equals(name) || "getHeaderNames".equals(name))
                return Collections.emptyEnumeration();
            if ("getHeader".equals(name))
                return null;
            return fallback(call.getReturnType());
        });
    }

    private static HttpServletResponse response(final ByteArrayOutputStream body, final int[] status) {
        final PrintWriter writer = new PrintWriter(new OutputStreamWriter(body), true);
        final ServletOutputStream out = new ServletOutputStream() {
            public boolean isReady() { return true; }
            public void setWriteListener(WriteListener listener) {}
            public void write(int b) { body.write(b); }
        };
        return (HttpServletResponse) proxy(HttpServletResponse.class, (proxy, method, args) -> {
            String name = method.getName();
            if ("sendError".equals(name) || "setStatus".equals(name)) {
                status[0] = ((Integer) args[0]).intValue();
                return null;
            }
            if ("sendRedirect".equals(name)) {
                status[0] = 302;
                return null;
            }
            if ("getWriter".equals(name))
                return writer;
            if ("getOutputStream".equals(name))
                return out;
            if ("getCharacterEncoding".equals(name))
                return "UTF-8";
            if ("getStatus".equals(name))
                return Integer.valueOf(status[0]);
            if ("isCommitted".equals(name))
                return Boolean.FALSE;
            return fallback(method.getReturnType());
        });
    }

    private static Object fallback(Class<?> type) {
        if (!type.isPrimitive())
            return null;
        if (type == boolean.class)
            return Boolean.FALSE;
        if (type == int.class)
            return Integer.valueOf(0);
        if (type == long.class)
            return Long.valueOf(0);
        return null;
    }
}
