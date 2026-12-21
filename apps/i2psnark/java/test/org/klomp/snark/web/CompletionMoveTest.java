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
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import javax.servlet.ServletConfig;
import javax.servlet.ServletContext;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import net.i2p.I2PAppContext;

import org.klomp.snark.I2PSnarkUtil;
import org.klomp.snark.MetaInfo;
import org.klomp.snark.Snark;
import org.klomp.snark.SnarkManager;
import org.klomp.snark.Storage;

/**
 * Completion notification followed by a folder move, including an open handle
 * and a permission failure. No router and no peer traffic.
 *
 * i2p.dir.base and i2p.dir.config must be set before the JVM starts.
 */
public class CompletionMoveTest {
    private int passed;
    private int failed;
    private File root;
    private File data;
    private File complete;
    private File download;
    private File done;
    private I2PSnarkUtil util;

    public static void main(String[] args) throws Exception {
        CompletionMoveTest test = new CompletionMoveTest();
        test.run();
        if (test.failed > 0) {
            System.err.println(test.failed + " failed, " + test.passed + " passed");
            System.exit(1);
        }
        System.out.println("OK " + test.passed + " checks");
    }

    private void run() throws Exception {
        root = new File(System.getProperty("i2p.dir.config")).getParentFile();
        deleteTree(new File(root, "move-data"));
        deleteTree(new File(root, "move-complete"));
        deleteTree(new File(root, "move-download"));
        deleteTree(new File(root, "move-done"));
        deleteTree(new File(root, "locked-data"));
        deleteTree(new File(root, "locked-complete"));
        deleteTree(new File(root, "locked-download"));
        deleteTree(new File(root, "locked-done"));
        data = dir("move-data");
        complete = dir("move-complete");
        download = dir("move-download");
        done = dir("move-done");
        util = new I2PSnarkUtil(I2PAppContext.getGlobalContext());
        util.setFilesPublic(true);

        File single = new File(data, "single-complete.bin");
        write(single, "single-bytes-payload");
        torrent(single, new File(download, "single-complete.bin.torrent"));

        File multi = new File(data, "multi-complete");
        multi.mkdirs();
        write(new File(multi, "a.bin"), "multi-a");
        write(new File(multi, "b.bin"), "multi-b");
        torrent(multi, new File(download, "multi-complete.torrent"));

        writeConfig(true);
        I2PSnarkServlet servlet = start();
        SnarkManager mgr = manager(servlet);
        waitFor(mgr, 2, 30000);
        waitMoved(mgr, "single-complete.bin", 20000);
        waitMoved(mgr, "multi-complete", 20000);

        Snark singleSnark = find(mgr, "single-complete.bin");
        Snark multiSnark = find(mgr, "multi-complete");
        check("single-file data and .torrent move to the completed folders",
              moved(singleSnark) && read(singleSnark.getStorage().getBase()).equals("single-bytes-payload")
              && new File(done, "single-complete.bin.torrent").isFile()
              && !new File(download, "single-complete.bin.torrent").exists()
              && !new File(data, "single-complete.bin").exists());
        check("multi-file data and .torrent move to the completed folders",
              moved(multiSnark)
              && new File(multiSnark.getStorage().getBase(), "a.bin").isFile()
              && new File(multiSnark.getStorage().getBase(), "b.bin").isFile()
              && new File(done, "multi-complete.torrent").isFile()
              && !new File(download, "multi-complete.torrent").exists()
              && !new File(data, "multi-complete").exists());
        mgr.torrentComplete(singleSnark);
        mgr.torrentComplete(multiSnark);
        Thread.sleep(800);
        check("a later completion notice leaves seeding paths in the completed folders",
              moved(singleSnark) && moved(multiSnark)
              && singleSnark.getStorage().getBase().isFile()
              && multiSnark.getStorage().getBase().isDirectory());

        // Completion path again, with a UI-style handle and a details lookup.
        RandomAccessFile held = new RandomAccessFile(singleSnark.getStorage().getBase(), "r");
        final I2PSnarkServlet lookupServlet = servlet;
        final SnarkManager lookupMgr = mgr;
        Thread lookup = new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < 20; i++) {
                    lookupServlet.getResource("/single-complete.bin");
                    lookupMgr.getTorrentByBaseName("single-complete.bin");
                }
            }
        }, "completion-lookup");
        lookup.start();
        mgr.torrentComplete(singleSnark);
        lookup.join(5000);
        held.close();
        Thread.sleep(500);
        int xhrFail = 0;
        for (int i = 0; i < 6; i++) {
            Resp ajax = hit(servlet, "/.ajax/xhr1.html");
            if (ajax.status != 200 || ajax.text.indexOf("snarkTorrent") < 0)
                xhrFail++;
            mgr.torrentComplete(singleSnark);
            mgr.torrentComplete(multiSnark);
        }
        check("torrent-list refresh stays available while completions are routed", xhrFail == 0);
        check("repeat completion with an open handle and UI lookup keeps the moved file",
              singleSnark.getStorage().getBase().isFile()
              && read(singleSnark.getStorage().getBase()).equals("single-bytes-payload")
              && mgr.getTorrentByBaseName("single-complete.bin") == singleSnark);

        File incompletePayload = new File(data, "partial.bin");
        write(incompletePayload, "partial");
        torrent(incompletePayload, new File(download, "partial.bin.torrent"));
        incompletePayload.delete();
        Method earlyScan = SnarkManager.class.getDeclaredMethod("monitorTorrents", boolean.class);
        earlyScan.setAccessible(true);
        earlyScan.invoke(mgr, Boolean.FALSE);
        waitFor(mgr, 3, 30000);
        Snark partial = findPartial(mgr);
        mgr.stopTorrent(singleSnark, false);
        mgr.stopTorrent(multiSnark, false);
        if (partial != null)
            mgr.stopTorrent(partial, false);
        boolean completeStatus = singleSnark.isStopped() && singleSnark.getStorage().complete()
            && multiSnark.isStopped() && multiSnark.getStorage().complete();
        File singleTorrent = new File(done, "single-complete.bin.torrent");
        File multiTorrent = new File(done, "multi-complete.torrent");
        File partialTorrent = new File(download, "partial.bin.torrent");
        byte[] singleMeta = Files.readAllBytes(singleTorrent.toPath());
        byte[] multiMeta = Files.readAllBytes(multiTorrent.toPath());
        mgr.removeTorrentKeepingFiles(singleSnark);
        mgr.removeTorrentKeepingFiles(multiSnark);
        if (partial != null)
            mgr.removeTorrentKeepingFiles(partial);
        Method scan = SnarkManager.class.getDeclaredMethod("monitorTorrents", boolean.class);
        scan.setAccessible(true);
        scan.invoke(mgr, Boolean.FALSE);
        Thread.sleep(400);
        boolean filesKept = singleTorrent.isFile() && multiTorrent.isFile() && partialTorrent.isFile()
            && ArraysEquals(singleMeta, Files.readAllBytes(singleTorrent.toPath()))
            && ArraysEquals(multiMeta, Files.readAllBytes(multiTorrent.toPath()))
            && new File(complete, "single-complete.bin").isFile()
            && new File(complete, "multi-complete/a.bin").isFile()
            && new File(complete, "multi-complete/b.bin").isFile();
        boolean gone = find(mgr, "single-complete.bin") == null
            && find(mgr, "multi-complete") == null
            && findPartial(mgr) == null;
        check("remove stopped drops stopped and completed torrents and keeps .torrent and data files",
              completeStatus && partial != null && filesKept && gone);
        check("the folder scan does not add a removed torrent back", gone && mgr.getTorrents().isEmpty());

        servlet.destroy();
        servlet = start();
        mgr = manager(servlet);
        Thread.sleep(4500);
        scan = SnarkManager.class.getDeclaredMethod("monitorTorrents", boolean.class);
        scan.setAccessible(true);
        scan.invoke(mgr, Boolean.FALSE);
        check("removed torrents stay off the list after restart",
              mgr.getTorrents().isEmpty()
              && singleTorrent.isFile()
              && multiTorrent.isFile()
              && partialTorrent.isFile()
              && new File(complete, "single-complete.bin").isFile());

        servlet.destroy();

        // Permission failure: completed-data folder cannot be written.
        File lockedData = dir("locked-data");
        File lockedComplete = dir("locked-complete");
        File lockedDownload = dir("locked-download");
        File lockedDone = dir("locked-done");
        File payload = new File(lockedData, "denied.bin");
        write(payload, "denied-bytes");
        torrent(payload, new File(lockedDownload, "denied.bin.torrent"));
        data = lockedData;
        complete = lockedComplete;
        download = lockedDownload;
        done = lockedDone;
        writeConfig(true);
        if (!lockedComplete.setWritable(false)) {
            check("permission failure leaves the completed download in place", false);
            return;
        }
        servlet = start();
        mgr = manager(servlet);
        waitFor(mgr, 1, 30000);
        Thread.sleep(1500);
        Snark denied = find(mgr, "denied.bin");
        boolean kept = denied != null && denied.getStorage() != null
                       && denied.getStorage().getBase().isFile()
                       && read(denied.getStorage().getBase()).equals("denied-bytes")
                       && !new File(lockedComplete, "denied.bin").exists()
                       && mgr.getTorrents().size() == 1;
        lockedComplete.setWritable(true);
        check("permission failure leaves the completed download in place", kept);
        servlet.destroy();
        lockedComplete.setWritable(true);
    }

    private void waitMoved(SnarkManager mgr, String name, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Snark snark = find(mgr, name);
            if (moved(snark))
                return;
            Thread.sleep(100);
        }
    }

    private boolean moved(Snark snark) {
        if (snark == null || snark.getStorage() == null)
            return false;
        File base = snark.getStorage().getBase();
        File torrent = new File(snark.getName());
        return base.exists()
               && base.getAbsolutePath().startsWith(complete.getAbsolutePath())
               && torrent.isFile()
               && torrent.getParentFile().getAbsolutePath().equals(done.getAbsolutePath());
    }

    private Snark findPartial(SnarkManager mgr) {
        for (Snark snark : mgr.getTorrents()) {
            String base = snark.getBaseName();
            String meta = snark.getMetaInfo() != null ? snark.getMetaInfo().getName() : null;
            if ((base != null && base.indexOf("partial") >= 0) || (meta != null && meta.indexOf("partial") >= 0)
                || (snark.getName() != null && snark.getName().indexOf("partial") >= 0))
                return snark;
        }
        return null;
    }

    private Snark find(SnarkManager mgr, String name) {
        for (Snark snark : mgr.getTorrents()) {
            if (name.equals(snark.getBaseName()) || name.equals(snark.getMetaInfo() != null ? snark.getMetaInfo().getName() : null))
                return snark;
        }
        return null;
    }

    private void writeConfig(boolean move) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("i2psnark.dir", data.getAbsolutePath());
        cfg.setProperty("i2psnark.filesPublic", "true");
        cfg.setProperty("i2psnark.autoStart", "false");
        cfg.setProperty("i2psnark.moveCompleted", Boolean.toString(move));
        cfg.setProperty("i2psnark.completeDir", complete.getAbsolutePath());
        cfg.setProperty("i2psnark.torrentDownloadDir", download.getAbsolutePath());
        cfg.setProperty("i2psnark.torrentDoneDir", done.getAbsolutePath());
        FileOutputStream out = new FileOutputStream(new File(System.getProperty("i2p.dir.config"), "i2psnark.config"));
        cfg.store(out, "completion-move");
        out.close();
    }

    private void torrent(File payload, File torrentFile) throws Exception {
        Storage storage = new Storage(util, payload, "http://tracker.example.i2p/announce", null, "completion", false, null);
        MetaInfo meta = storage.getMetaInfo();
        storage.close();
        FileOutputStream out = new FileOutputStream(torrentFile);
        out.write(meta.getTorrentData());
        out.close();
    }

    private I2PSnarkServlet start() throws Exception {
        I2PSnarkServlet servlet = new I2PSnarkServlet();
        servlet.init(configStub());
        return servlet;
    }

    private void waitFor(SnarkManager mgr, int count, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (mgr.getTorrents().size() < count && System.currentTimeMillis() < deadline)
            Thread.sleep(100);
        Thread.sleep(400);
    }

    private File dir(String name) {
        File dir = new File(root, name);
        dir.mkdirs();
        return dir;
    }

    private static void write(File file, String text) throws Exception {
        File parent = file.getParentFile();
        if (parent != null)
            parent.mkdirs();
        FileOutputStream out = new FileOutputStream(file);
        out.write(text.getBytes("UTF-8"));
        out.close();
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists())
            return;
        file.setWritable(true);
        File[] kids = file.listFiles();
        if (kids != null) {
            for (int i = 0; i < kids.length; i++)
                deleteTree(kids[i]);
        }
        file.delete();
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), "UTF-8");
    }

    private static boolean ArraysEquals(byte[] left, byte[] right) {
        return java.util.Arrays.equals(left, right);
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

    private static Object proxy(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class[] { type }, handler);
    }

    private static ServletConfig configStub() {
        final ServletContext ctx = (ServletContext) proxy(ServletContext.class, (proxy, method, args) -> {
            if ("getContextPath".equals(method.getName()))
                return "/i2psnark";
            if ("getClassLoader".equals(method.getName()))
                return CompletionMoveTest.class.getClassLoader();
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

    private Resp hit(I2PSnarkServlet servlet, String path) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int[] status = new int[] { 200 };
        HttpSession session = (HttpSession) proxy(HttpSession.class, (proxy, method, args) -> {
            if ("getId".equals(method.getName()))
                return "completion";
            return fallback(method.getReturnType());
        });
        HttpServletResponse resp = response(body, status);
        HttpServletRequest req = request(path, session);
        servlet.doGet(req, resp);
        resp.getWriter().flush();
        Resp out = new Resp();
        out.status = status[0];
        out.text = body.toString("UTF-8");
        return out;
    }

    private static final class Resp {
        int status;
        String text;
    }

    private static HttpServletRequest request(String path, HttpSession session) {
        return (HttpServletRequest) proxy(HttpServletRequest.class, (proxy, call, args) -> {
            String name = call.getName();
            if ("getMethod".equals(name))
                return "GET";
            if ("getServletPath".equals(name))
                return path;
            if ("getContextPath".equals(name))
                return "/i2psnark";
            if ("getRequestURI".equals(name))
                return "/i2psnark" + path;
            if ("getRequestURL".equals(name))
                return new StringBuffer("http://127.0.0.1/i2psnark" + path);
            if ("getSession".equals(name))
                return session;
            if ("getParameterMap".equals(name))
                return Collections.emptyMap();
            if ("getParameterNames".equals(name) || "getHeaders".equals(name) || "getHeaderNames".equals(name))
                return Collections.emptyEnumeration();
            if ("getCharacterEncoding".equals(name))
                return "UTF-8";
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
