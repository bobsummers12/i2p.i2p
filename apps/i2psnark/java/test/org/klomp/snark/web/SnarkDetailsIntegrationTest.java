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
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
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
 * End-to-end details, comments, file, and .torrent requests after folder routing.
 * No router and no torrent traffic. Torrents are added stopped.
 *
 * i2p.dir.base and i2p.dir.config must be set before the JVM starts, because
 * I2PAppContext reads them once.
 */
public class SnarkDetailsIntegrationTest {
    private int passed;
    private int failed;
    private File root;
    private File data;
    private File complete;
    private File download;
    private File done;
    private I2PSnarkUtil util;

    public static void main(String[] args) throws Exception {
        SnarkDetailsIntegrationTest test = new SnarkDetailsIntegrationTest();
        test.run();
        if (test.failed > 0) {
            System.err.println(test.failed + " failed, " + test.passed + " passed");
            System.exit(1);
        }
        System.out.println("OK " + test.passed + " checks");
    }

    private void run() throws Exception {
        root = new File(System.getProperty("i2p.dir.config")).getParentFile();
        data = dir("data dir");
        complete = dir("complete data");
        download = dir("torrents downloading");
        done = dir("torrents done");
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        util = new I2PSnarkUtil(ctx);
        util.setFilesPublic(true);

        File album = new File(data, "Plain Album");
        album.mkdirs();
        write(new File(album, "clip.bin"), "hello-movie");
        torrent(album, new File(download, "Plain Album.torrent"));

        File dots = new File(data, "Movie..2025");
        dots.mkdirs();
        write(new File(dots, "clip.bin"), "dots-bytes");
        torrent(dots, new File(download, "Movie..2025.torrent"));

        File dots3 = new File(data, "foo...bar");
        dots3.mkdirs();
        write(new File(dots3, "clip.bin"), "dots3");
        torrent(dots3, new File(download, "foo...bar.torrent"));

        File single = new File(data, "solo file.bin");
        write(single, "single-bytes");
        torrent(single, new File(download, "solo file.bin.torrent"));

        File weird = new File(data, "What:Ever?");
        weird.mkdirs();
        write(new File(weird, "a.bin"), "weird-bytes");
        torrent(weird, new File(download, "What_Ever_.torrent"));

        // Incomplete torrent stays in the downloading folder.
        File partial = new File(data, "still going");
        partial.mkdirs();
        write(new File(partial, "part.bin"), "partial-bytes");
        torrent(partial, new File(download, "still going.torrent"));
        deleteTree(partial);

        writeConfig();

        I2PSnarkServlet servlet = start();
        SnarkManager mgr = manager(servlet);
        waitFor(mgr, 6);
        check("completed torrents moved out of the data and downloading folders",
              moved(mgr, "Plain Album") && moved(mgr, "Movie..2025") && moved(mgr, "solo file.bin")
              && new File(download, "still going.torrent").isFile());

        HttpSession session = session();
        details(servlet, session, "multi-file details after the move", nameOf(mgr, "Plain Album"), "clip.bin");
        details(servlet, session, "name containing two dots", nameOf(mgr, "Movie..2025"), "clip.bin");
        details(servlet, session, "name containing three dots", nameOf(mgr, "foo...bar"), "clip.bin");
        details(servlet, session, "single-file details after the move", nameOf(mgr, "solo file.bin"), null);
        details(servlet, session, "filtered metainfo name", filteredName(mgr), "a.bin");
        details(servlet, session, "incomplete torrent still downloading", nameOf(mgr, "still going"), "part.bin");

        comment(servlet, session, nameOf(mgr, "Plain Album"), "moved folder comment");
        comment(servlet, session, nameOf(mgr, "Movie..2025"), "dots comment");

        file(servlet, session, "multi-file download", "/" + enc(nameOf(mgr, "Plain Album")) + "/clip.bin", "hello-movie");
        file(servlet, session, "single-file download", "/" + enc(nameOf(mgr, "solo file.bin")), "single-bytes");
        torrentDownload(servlet, session, "torrent download from torrents done", "/" + enc("Plain Album.torrent"));
        torrentDownload(servlet, session, "torrent download from downloading folder", "/" + enc("still going.torrent"));

        // Encoded details URL, as a browser sends it. Jetty decodes servletPath;
        // the servlet must also accept the encoded form.
        Resp encoded = hit(servlet, session, "GET", "/" + enc(nameOf(mgr, "Plain Album")) + "/", null, false);
        check("encoded details URL renders the torrent page",
              encoded.status == 200 && encoded.text.contains("snarkTorrentInfo")
              && encoded.text.contains("snarkCommentSection"));

        servlet.destroy();

        servlet = start();
        mgr = manager(servlet);
        waitFor(mgr, 6);
        session = session();
        check("restart reloads moved data from the saved base path", moved(mgr, "Plain Album"));
        details(servlet, session, "details after restart", nameOf(mgr, "Plain Album"), "clip.bin");
        details(servlet, session, "dotted name after restart", nameOf(mgr, "Movie..2025"), "clip.bin");
        details(servlet, session, "single-file details after restart", nameOf(mgr, "solo file.bin"), null);
        comment(servlet, session, nameOf(mgr, "solo file.bin"), "comment after restart");
        file(servlet, session, "file download after restart", "/" + enc(nameOf(mgr, "Plain Album")) + "/clip.bin", "hello-movie");
        torrentDownload(servlet, session, "torrent download after restart", "/" + enc("Plain Album.torrent"));
        servlet.destroy();
    }

    private void details(I2PSnarkServlet servlet, HttpSession session, String label, String baseName, String fileName) throws Exception {
        if (baseName == null) {
            check(label, false);
            return;
        }
        Resp resp = hit(servlet, session, "GET", "/" + baseName + "/", null, true);
        boolean ok = resp.status == 200 && resp.text.contains("snarkTorrentInfo")
                     && resp.text.contains("snarkCommentSection")
                     && resp.text.contains("Torrent file")
                     && !resp.text.contains("Does Not Exist")
                     && !resp.text.contains("Resource Not found");
        if (fileName != null)
            ok = ok && resp.text.contains(fileName);
        if (!ok)
            System.out.println("  status=" + resp.status + " len=" + resp.text.length()
                               + " body=" + resp.text.substring(0, Math.min(180, resp.text.length())).replace('\n', ' '));
        check(label, ok);
    }

    private void comment(I2PSnarkServlet servlet, HttpSession session, String baseName, String text) throws Exception {
        Resp page = hit(servlet, session, "GET", "/" + baseName + "/", null, true);
        String nonce = nonce(page.text);
        Map<String, String[]> params = new HashMap<String, String[]>();
        params.put("nonce", new String[] { nonce });
        params.put("addComment", new String[] { "Rate and Comment" });
        params.put("nofilter_newComment", new String[] { text });
        params.put("myRating", new String[] { "4" });
        Resp posted = hit(servlet, session, "POST", "/" + baseName + "/", params, true);
        Resp again = hit(servlet, session, "GET", "/" + baseName + "/", null, true);
        boolean ok = nonce != null && posted.status == 303 && again.status == 200 && again.text.contains(text);
        if (!ok)
            System.out.println("  nonce=" + nonce + " post=" + posted.status + " get=" + again.status
                               + " found=" + again.text.contains(text));
        check("comment posted and read back for " + baseName, ok);
    }

    private void file(I2PSnarkServlet servlet, HttpSession session, String label, String path, String expected) throws Exception {
        Resp resp = hit(servlet, session, "GET", path, null, true);
        check(label, resp.status == 200 && expected.equals(resp.text));
    }

    private void torrentDownload(I2PSnarkServlet servlet, HttpSession session, String label, String path) throws Exception {
        Resp resp = hit(servlet, session, "GET", path, null, true);
        check(label, resp.status == 200 && resp.text.startsWith("d") && resp.text.contains("announce"));
    }

    private boolean moved(SnarkManager mgr, String metaName) {
        Snark snark = find(mgr, metaName);
        if (snark == null || snark.getStorage() == null)
            return false;
        File base = snark.getStorage().getBase();
        File torrent = new File(snark.getName());
        return base.getAbsolutePath().startsWith(complete.getAbsolutePath())
               && torrent.getParentFile().getAbsolutePath().equals(done.getAbsolutePath())
               && base.exists() && torrent.isFile();
    }

    private String nameOf(SnarkManager mgr, String metaName) {
        Snark snark = find(mgr, metaName);
        return snark == null ? null : snark.getBaseName();
    }

    private String filteredName(SnarkManager mgr) {
        for (Snark snark : mgr.getTorrents()) {
            if (snark.getMetaInfo() != null && "What:Ever?".equals(snark.getMetaInfo().getName()))
                return snark.getBaseName();
        }
        return null;
    }

    private Snark find(SnarkManager mgr, String metaName) {
        for (Snark snark : mgr.getTorrents()) {
            if (snark.getMetaInfo() != null && metaName.equals(snark.getMetaInfo().getName()))
                return snark;
            if (metaName.equals(snark.getBaseName()))
                return snark;
        }
        return null;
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
        cfg.setProperty("i2psnark.comments", "true");
        cfg.setProperty("i2psnark.ratings", "true");
        cfg.setProperty("i2psnark.commentsName", "tester");
        FileOutputStream out = new FileOutputStream(new File(System.getProperty("i2p.dir.config"), "i2psnark.config"));
        cfg.store(out, "details");
        out.close();
    }

    private I2PSnarkServlet start() throws Exception {
        I2PSnarkServlet servlet = new I2PSnarkServlet();
        servlet.init(configStub());
        return servlet;
    }

    private void waitFor(SnarkManager mgr, int count) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (mgr.getTorrents().size() < count && System.currentTimeMillis() < deadline)
            Thread.sleep(200);
        // Routing runs when the torrent is added. Give the monitor a moment to finish moves.
        Thread.sleep(500);
    }

    private void torrent(File payload, File torrentFile) throws Exception {
        torrentNamed(payload, payload.getName(), torrentFile);
    }

    private void torrentNamed(File payload, String metaName, File torrentFile) throws Exception {
        Storage storage = new Storage(util, payload, "http://tracker.example.i2p/announce", null, "details", false, null);
        MetaInfo meta = storage.getMetaInfo();
        storage.close();
        if (!metaName.equals(meta.getName())) {
            // Storage names the torrent from the payload. Rebuild with the requested metainfo name
            // by creating the payload under that name when the filesystem allows it.
            File named = new File(payload.getParentFile(), metaName);
            if (!payload.equals(named)) {
                if (payload.isDirectory())
                    copyTree(payload, named);
                else
                    Files.copy(payload.toPath(), named.toPath());
                Storage renamed = new Storage(util, named, "http://tracker.example.i2p/announce", null, "details", false, null);
                meta = renamed.getMetaInfo();
                renamed.close();
                deleteTree(named);
            }
        }
        FileOutputStream out = new FileOutputStream(torrentFile);
        out.write(meta.getTorrentData());
        out.close();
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

    private static String enc(String name) {
        return name.replace(" ", "%20");
    }

    private File dir(String name) {
        File dir = new File(root, name);
        dir.mkdirs();
        return dir;
    }

    private static void write(File file, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        out.write(text.getBytes("UTF-8"));
        out.close();
    }

    private static void copyTree(File from, File to) throws Exception {
        if (from.isDirectory()) {
            to.mkdirs();
            File[] kids = from.listFiles();
            if (kids != null) {
                for (int i = 0; i < kids.length; i++)
                    copyTree(kids[i], new File(to, kids[i].getName()));
            }
        } else {
            Files.copy(from.toPath(), to.toPath());
        }
    }

    private static void deleteTree(File file) {
        File[] kids = file.listFiles();
        if (kids != null) {
            for (int i = 0; i < kids.length; i++)
                deleteTree(kids[i]);
        }
        file.delete();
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

    private static final class Resp {
        int status;
        String text;
    }

    private Resp hit(I2PSnarkServlet servlet, HttpSession session, String method, String path,
                     Map<String, String[]> params, boolean decoded) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int[] status = new int[] { 200 };
        String servletPath = decoded ? TorrentResources.decodePath(path) : path;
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
                return SnarkDetailsIntegrationTest.class.getClassLoader();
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
                return "details";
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
            if ("setStatus".equals(name)) {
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
