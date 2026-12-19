package org.klomp.snark.web;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.List;

/**
 * Resolve an I2PSnark URL path to a registered torrent's data or .torrent file.
 * Paths are never mapped onto the data directory unless a registered torrent
 * actually stores its data or .torrent file there.
 */
public final class TorrentResources {

    public static final class Registered {
        public final String baseName;
        public final String metaName;
        public final File dataBase;
        public final File torrentFile;

        public Registered(String baseName, File dataBase, File torrentFile) {
            this(baseName, baseName, dataBase, torrentFile);
        }

        public Registered(String baseName, String metaName, File dataBase, File torrentFile) {
            this.baseName = baseName;
            this.metaName = metaName;
            this.dataBase = dataBase;
            this.torrentFile = torrentFile;
        }
    }

    private TorrentResources() {}

    /**
     * Decode a request path when it is still percent-encoded.
     * A name that merely contains '%' is left unchanged if decoding fails.
     */
    public static String decodePath(String path) {
        if (path == null || path.indexOf('%') < 0)
            return path;
        try {
            String decoded = new URI(path).getPath();
            return decoded != null ? decoded : path;
        } catch (Exception e) {
            return path;
        }
    }

    /**
     * @param pathInContext request path beginning with /
     * @return the registered file or directory, or null if the path is not a
     *         registered torrent resource or escapes that torrent
     */
    public static File resolve(String pathInContext, List<Registered> torrents) {
        String path = decodePath(pathInContext);
        if (path == null || torrents == null || !path.startsWith("/"))
            return null;
        if (path.indexOf('\\') >= 0 || hasDotDotSegment(path))
            return null;
        String rel = path.substring(1);
        if (rel.endsWith("/"))
            rel = rel.substring(0, rel.length() - 1);
        if (rel.length() == 0)
            return null;

        String top = rel;
        String child = "";
        int slash = rel.indexOf('/');
        if (slash >= 0) {
            top = rel.substring(0, slash);
            child = rel.substring(slash + 1);
        }
        if (top.length() == 0 || top.equals(".") || top.equals(".."))
            return null;
        if (child.length() > 0 && hasDotDotSegment("/" + child))
            return null;

        if (child.length() == 0 && top.toLowerCase().endsWith(".torrent")) {
            File torrent = torrentNamed(top, torrents);
            if (torrent != null)
                return torrent;
        }

        Registered match = find(top, torrents);
        if (match == null || match.dataBase == null)
            return null;
        File target = child.length() == 0 ? match.dataBase : new File(match.dataBase, child);
        if (!inside(match.dataBase, target))
            return null;
        return target;
    }

    /**
     * True when the path is the details URL of a registered torrent that has no
     * data directory yet, such as a magnet.
     */
    public static boolean isRegisteredDetails(String pathInContext, List<Registered> torrents) {
        String path = decodePath(pathInContext);
        if (path == null || torrents == null || !path.startsWith("/"))
            return false;
        if (hasDotDotSegment(path))
            return false;
        String rel = path.substring(1);
        if (rel.endsWith("/"))
            rel = rel.substring(0, rel.length() - 1);
        if (rel.length() == 0 || rel.indexOf('/') >= 0)
            return false;
        Registered match = find(rel, torrents);
        return match != null && match.dataBase == null;
    }

    /** True when any slash-separated segment is exactly ".." or ".". */
    public static boolean hasDotDotSegment(String path) {
        if (path == null)
            return false;
        int start = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                String segment = path.substring(start, i);
                if (segment.equals("..") || segment.equals("."))
                    return true;
                start = i + 1;
            }
        }
        return false;
    }

    private static Registered find(String top, List<Registered> torrents) {
        for (int i = 0; i < torrents.size(); i++) {
            Registered reg = torrents.get(i);
            if (reg == null)
                continue;
            if (top.equals(reg.baseName) || top.equals(reg.metaName))
                return reg;
        }
        return null;
    }

    private static File torrentNamed(String fileName, List<Registered> torrents) {
        File found = null;
        for (int i = 0; i < torrents.size(); i++) {
            Registered reg = torrents.get(i);
            if (reg == null || reg.torrentFile == null)
                continue;
            if (!fileName.equals(reg.torrentFile.getName()))
                continue;
            if (!reg.torrentFile.isFile())
                continue;
            if (found != null)
                return null;
            found = reg.torrentFile;
        }
        return found;
    }

    /** True when {@code target} is {@code base} or a path inside it, after canonicalization. */
    public static boolean inside(File base, File target) {
        if (base == null || target == null)
            return false;
        try {
            File root = base.getCanonicalFile();
            File file = target.getCanonicalFile();
            if (file.equals(root))
                return true;
            if (!root.isDirectory())
                return false;
            String prefix = root.getPath();
            if (!prefix.endsWith(File.separator))
                prefix = prefix + File.separator;
            return file.getPath().startsWith(prefix);
        } catch (IOException ioe) {
            return false;
        }
    }
}
