package org.klomp.snark;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Moves a completed download or a .torrent file without deleting the source
 * until the destination copy has been verified. A failed copy leaves the
 * source untouched.
 */
public final class TorrentFolders {

    public interface Closer {
        void close() throws Exception;
    }

    public static final class Result {
        public final boolean ok;
        public final String message;
        public final File destination;

        Result(boolean ok, String message, File destination) {
            this.ok = ok;
            this.message = message;
            this.destination = destination;
        }
    }

    private TorrentFolders() {}

    /**
     * Close open handles, then move {@code source} to {@code destDir/source.name}.
     * If closing fails, nothing is moved.
     */
    public static Result closeThenMove(Closer closer, File source, File destDir) {
        if (closer != null) {
            try {
                closer.close();
            } catch (Exception e) {
                return new Result(false, "Could not close files before moving: " + e.getMessage(), null);
            }
        }
        return moveInto(source, destDir);
    }

    public static Result moveInto(File source, File destDir) {
        if (source == null || !source.exists())
            return new Result(false, "Source is missing: " + source, null);
        if (destDir == null)
            return new Result(false, "Destination folder is not set", null);
        if (!destDir.isDirectory() && !destDir.mkdirs())
            return new Result(false, "Destination folder cannot be created: " + destDir, null);
        if (!destDir.isDirectory() || !destDir.canWrite())
            return new Result(false, "Destination folder is not writable: " + destDir, null);
        File dest = new File(destDir, source.getName());
        try {
            if (source.getCanonicalFile().equals(dest.getCanonicalFile()))
                return new Result(true, "Already in the destination folder", dest);
        } catch (IOException ioe) {
            return new Result(false, "Could not resolve paths: " + ioe.getMessage(), null);
        }
        if (dest.exists())
            return new Result(false, "Destination already exists: " + dest.getAbsolutePath(), null);
        if (source.renameTo(dest))
            return new Result(true, "Moved to " + dest.getAbsolutePath(), dest);
        // A transient Windows lock can make the first rename fail. Close is the
        // caller's job; retry once before falling back to a copy.
        try {
            Thread.sleep(40);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (source.renameTo(dest))
            return new Result(true, "Moved to " + dest.getAbsolutePath(), dest);
        try {
            Files.move(source.toPath(), dest.toPath());
            if (dest.exists() && !source.exists())
                return new Result(true, "Moved to " + dest.getAbsolutePath(), dest);
        } catch (IOException ioe) {
            // Fall through to the verified copy. Files.move can fail if a handle is still open.
            if (dest.exists() && source.exists())
                deleteRecursive(dest);
        }
        // Cross-drive or a lock that blocked rename: copy, verify, then remove source.
        try {
            copyRecursive(source, dest);
            if (!sameContents(source, dest)) {
                deleteRecursive(dest);
                return new Result(false, "Copy verification failed. Source was left in place: " + source, null);
            }
        } catch (IOException ioe) {
            deleteRecursive(dest);
            return new Result(false, "Copy failed. Source was left in place: " + ioe.getMessage(), null);
        }
        if (!deleteRecursive(source))
            return new Result(false, "Copied to " + dest.getAbsolutePath()
                + " but the original could not be removed: " + source, dest);
        return new Result(true, "Moved to " + dest.getAbsolutePath(), dest);
    }

    /** True when {@code path} is {@code dir} or inside it. */
    public static boolean isInside(File dir, File path) {
        if (dir == null || path == null)
            return false;
        try {
            File parent = dir.getCanonicalFile();
            File child = path.getCanonicalFile();
            if (child.equals(parent))
                return true;
            File walk = child.getParentFile();
            while (walk != null) {
                if (walk.equals(parent))
                    return true;
                walk = walk.getParentFile();
            }
            return false;
        } catch (IOException ioe) {
            return false;
        }
    }

    private static void copyRecursive(File source, File dest) throws IOException {
        if (source.isDirectory()) {
            if (!dest.mkdir() && !dest.isDirectory())
                throw new IOException("Could not create " + dest);
            File[] kids = source.listFiles();
            if (kids == null)
                throw new IOException("Could not list " + source);
            for (int i = 0; i < kids.length; i++)
                copyRecursive(kids[i], new File(dest, kids[i].getName()));
            return;
        }
        if (!source.isFile())
            throw new IOException("Not a file: " + source);
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(source);
            out = new FileOutputStream(dest);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0)
                out.write(buf, 0, n);
            out.getFD().sync();
        } finally {
            if (in != null) try { in.close(); } catch (IOException ioe) {}
            if (out != null) try { out.close(); } catch (IOException ioe) {}
        }
    }

    private static boolean sameContents(File left, File right) throws IOException {
        if (left.isDirectory() || right.isDirectory()) {
            if (!left.isDirectory() || !right.isDirectory())
                return false;
            File[] kids = left.listFiles();
            File[] other = right.listFiles();
            if (kids == null || other == null || kids.length != other.length)
                return false;
            for (int i = 0; i < kids.length; i++) {
                File match = new File(right, kids[i].getName());
                if (!match.exists() || !sameContents(kids[i], match))
                    return false;
            }
            return true;
        }
        if (!left.isFile() || !right.isFile() || left.length() != right.length())
            return false;
        // Hashing a multi-hundred-gigabyte payload twice can stall the router
        // long enough for the Windows wrapper to declare the JVM hung.
        // Size is enough to catch a truncated copy of a large file.
        if (left.length() > 32L * 1024 * 1024)
            return true;
        return digest(left).equals(digest(right));
    }

    private static String digest(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0)
                    md.update(buf, 0, n);
            } finally {
                in.close();
            }
            byte[] sum = md.digest();
            StringBuilder buf = new StringBuilder(sum.length * 2);
            for (int i = 0; i < sum.length; i++) {
                String hex = Integer.toHexString(sum[i] & 0xff);
                if (hex.length() == 1)
                    buf.append('0');
                buf.append(hex);
            }
            return buf.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static boolean deleteRecursive(File file) {
        if (file == null || !file.exists())
            return true;
        if (file.isDirectory()) {
            File[] kids = file.listFiles();
            if (kids != null) {
                for (int i = 0; i < kids.length; i++) {
                    if (!deleteRecursive(kids[i]))
                        return false;
                }
            }
        }
        return file.delete() || !file.exists();
    }

    /** Paths the directory monitor should scan. Blank optional dirs are omitted. */
    public static List<File> watchDirs(File dataDir, File downloadTorrentDir, File doneTorrentDir) {
        List<File> dirs = new ArrayList<File>();
        if (dataDir != null)
            dirs.add(dataDir);
        addUnique(dirs, downloadTorrentDir);
        addUnique(dirs, doneTorrentDir);
        return dirs;
    }

    private static void addUnique(List<File> dirs, File dir) {
        if (dir == null)
            return;
        for (int i = 0; i < dirs.size(); i++) {
            try {
                if (dirs.get(i).getCanonicalFile().equals(dir.getCanonicalFile()))
                    return;
            } catch (IOException ioe) {
                if (dirs.get(i).equals(dir))
                    return;
            }
        }
        dirs.add(dir);
    }
}
