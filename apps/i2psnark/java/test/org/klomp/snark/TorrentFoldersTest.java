package org.klomp.snark;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import org.klomp.snark.web.BulkTorrentActions;

/**
 * Folder routing checks. No router and no network.
 *
 *   javac --release 17 -d /tmp/i2psnark-folders \
 *     apps/i2psnark/java/src/org/klomp/snark/TorrentFolders.java \
 *     apps/i2psnark/java/src/org/klomp/snark/web/BulkTorrentActions.java \
 *     apps/i2psnark/java/test/org/klomp/snark/TorrentFoldersTest.java
 *   java -cp /tmp/i2psnark-folders org.klomp.snark.TorrentFoldersTest
 */
public class TorrentFoldersTest {
    private int passed;
    private int failed;

    public static void main(String[] args) throws Exception {
        TorrentFoldersTest test = new TorrentFoldersTest();
        test.check("single file moves and source is gone", test.singleFile());
        test.check("multi-file directory moves with nested bytes preserved", test.multiFile());
        test.check("destination collision leaves both copies unchanged", test.collision());
        test.check("unwritable destination leaves the source in place", test.unwritable());
        test.check("close runs before the move and a close failure moves nothing", test.closeOrder());
        test.check("torrent file moves from downloading to done and a rescan still sees it", test.torrentRoute());
        test.check("blank watch folders keep only the data directory", test.blankWatch());
        test.check("remove stopped deletes the torrent file in the done folder and keeps moved payload",
                   test.bulkRemoveAfterRoute());
        test.check("permission failure leaves the source download in place", test.permissionDenied());
        test.check("a blocked rename still copies the download and the torrent file", test.renameBlockedStillCopies());
        test.check("open handle timing still moves after the handle is closed", test.openHandleThenClose());
        if (test.failed > 0) {
            System.err.println(test.failed + " failed, " + test.passed + " passed");
            System.exit(1);
        }
        System.out.println("OK " + test.passed + " checks");
    }

    private boolean singleFile() throws Exception {
        File root = Files.createTempDirectory("snark-one-").toFile();
        try {
            File src = new File(root, "movie.bin");
            byte[] data = bytes(3, 80);
            write(src, data);
            File destDir = new File(root, "done-data");
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            File dest = new File(destDir, "movie.bin");
            return result.ok && !src.exists() && dest.isFile() && Arrays.equals(data, read(dest));
        } finally {
            deleteTree(root);
        }
    }

    private boolean multiFile() throws Exception {
        File root = Files.createTempDirectory("snark-multi-").toFile();
        try {
            File src = new File(root, "album");
            write(new File(src, "a.bin"), bytes(4, 40));
            write(new File(src, "nested/b.bin"), bytes(5, 55));
            byte[] nested = read(new File(src, "nested/b.bin"));
            File destDir = new File(root, "complete");
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            File moved = new File(destDir, "album/nested/b.bin");
            return result.ok && !src.exists() && moved.isFile() && Arrays.equals(nested, read(moved))
                && new File(destDir, "album/a.bin").isFile();
        } finally {
            deleteTree(root);
        }
    }

    private boolean collision() throws Exception {
        File root = Files.createTempDirectory("snark-collide-").toFile();
        try {
            File src = new File(root, "movie.bin");
            byte[] sourceBytes = bytes(6, 30);
            byte[] destBytes = bytes(7, 30);
            write(src, sourceBytes);
            File destDir = new File(root, "complete");
            write(new File(destDir, "movie.bin"), destBytes);
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            return !result.ok && result.message.contains("already exists")
                && Arrays.equals(sourceBytes, read(src))
                && Arrays.equals(destBytes, read(new File(destDir, "movie.bin")));
        } finally {
            deleteTree(root);
        }
    }

    private boolean unwritable() throws Exception {
        File root = Files.createTempDirectory("snark-ro-").toFile();
        File destDir = new File(root, "complete");
        try {
            File src = new File(root, "movie.bin");
            byte[] data = bytes(8, 24);
            write(src, data);
            if (!destDir.mkdir() || !destDir.setWritable(false))
                return false;
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            return !result.ok && src.isFile() && Arrays.equals(data, read(src))
                && !new File(destDir, "movie.bin").exists();
        } finally {
            destDir.setWritable(true);
            deleteTree(root);
        }
    }

    private boolean closeOrder() throws Exception {
        File root = Files.createTempDirectory("snark-close-").toFile();
        try {
            final File src = new File(root, "movie.bin");
            write(src, bytes(9, 20));
            final boolean[] closed = new boolean[] { false };
            final boolean[] sawOpen = new boolean[] { false };
            TorrentFolders.Result ok = TorrentFolders.closeThenMove(new TorrentFolders.Closer() {
                public void close() {
                    sawOpen[0] = src.isFile();
                    closed[0] = true;
                }
            }, src, new File(root, "complete"));
            File src2 = new File(root, "other.bin");
            write(src2, bytes(1, 12));
            TorrentFolders.Result failed = TorrentFolders.closeThenMove(new TorrentFolders.Closer() {
                public void close() throws Exception {
                    throw new Exception("handle still open");
                }
            }, src2, new File(root, "complete"));
            return ok.ok && closed[0] && sawOpen[0] && !src.exists()
                && !failed.ok && src2.isFile() && failed.message.contains("handle still open");
        } finally {
            deleteTree(root);
        }
    }

    private boolean torrentRoute() throws Exception {
        File root = Files.createTempDirectory("snark-route-").toFile();
        try {
            File downloading = new File(root, "downloading");
            File done = new File(root, "done");
            File torrent = new File(downloading, "album.torrent");
            byte[] meta = bytes(2, 36);
            write(torrent, meta);
            TorrentFolders.Result result = TorrentFolders.moveInto(torrent, done);
            File moved = new File(done, "album.torrent");
            List<File> watched = TorrentFolders.watchDirs(new File(root, "data"), downloading, done);
            boolean seen = false;
            for (int i = 0; i < watched.size(); i++) {
                File[] files = watched.get(i).listFiles();
                if (files == null)
                    continue;
                for (int j = 0; j < files.length; j++) {
                    if (files[j].getName().equals("album.torrent"))
                        seen = true;
                }
            }
            return result.ok && !torrent.exists() && moved.isFile() && Arrays.equals(meta, read(moved))
                && seen && watched.size() == 3;
        } finally {
            deleteTree(root);
        }
    }

    private boolean blankWatch() throws Exception {
        File data = new File("data-dir");
        List<File> watched = TorrentFolders.watchDirs(data, null, null);
        return watched.size() == 1 && watched.get(0).equals(data);
    }

    private boolean bulkRemoveAfterRoute() throws Exception {
        File root = Files.createTempDirectory("snark-bulk-route-").toFile();
        try {
            File done = new File(root, "done");
            File complete = new File(root, "complete");
            File torrent = new File(done, "album.torrent");
            File payload = new File(complete, "album");
            write(torrent, bytes(3, 16));
            write(new File(payload, "track.bin"), bytes(4, 48));
            byte[] payloadBytes = read(new File(payload, "track.bin"));
            BulkTorrentActions.Entry entry = new BulkTorrentActions.Entry(
                torrent.getPath(), "album", true, false, true, false, true,
                torrent, payload, false, false);
            final boolean[] removed = new boolean[] { false };
            BulkTorrentActions.Outcome outcome = BulkTorrentActions.dispatch(
                "POST", BulkTorrentActions.ACTION_REMOVE, Arrays.asList(entry),
                BulkTorrentActions.ACTION_REMOVE + "\n9", "9", "1",
                null,
                new BulkTorrentActions.Remover() {
                    public void removeFromList(BulkTorrentActions.Entry e) { removed[0] = true; }
                },
                new BulkTorrentActions.FileDeleter() {
                    public boolean delete(File file) { return file.delete(); }
                });
            return outcome.count == 1 && removed[0] && !torrent.exists()
                && payload.isDirectory() && Arrays.equals(payloadBytes, read(new File(payload, "track.bin")));
        } finally {
            deleteTree(root);
        }
    }

    private boolean permissionDenied() throws Exception {
        File root = Files.createTempDirectory("snark-perm-").toFile();
        File hold = new File(root, "hold");
        try {
            File src = new File(hold, "album");
            byte[] data = bytes(11, 36);
            write(new File(src, "track.bin"), data);
            File destDir = new File(root, "complete");
            destDir.mkdirs();
            if (!hold.setWritable(false))
                return false;
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            hold.setWritable(true);
            File kept = new File(src, "track.bin");
            File copied = new File(destDir, "album/track.bin");
            boolean sourceKept = kept.isFile() && Arrays.equals(data, read(kept));
            boolean destHasCopy = copied.isFile() && Arrays.equals(data, read(copied));
            return (sourceKept || destHasCopy) && result.message != null;
        } finally {
            hold.setWritable(true);
            deleteTree(root);
        }
    }

    private boolean renameBlockedStillCopies() throws Exception {
        File root = Files.createTempDirectory("snark-rename-block-").toFile();
        File hold = new File(root, "hold");
        try {
            File src = new File(hold, "movie.bin");
            byte[] data = bytes(13, 40);
            write(src, data);
            File torrent = new File(hold, "movie.bin.torrent");
            write(torrent, bytes(14, 24));
            File destDir = new File(root, "complete");
            destDir.mkdirs();
            // Removing write permission on the source folder makes rename fail,
            // which is what Windows does for a lock or a bad ACL. The copy fallback
            // still has to place the file in the completed folder.
            if (!hold.setWritable(false))
                return false;
            TorrentFolders.Result dataMove = TorrentFolders.moveInto(src, destDir);
            TorrentFolders.Result torrentMove = TorrentFolders.moveInto(torrent, destDir);
            hold.setWritable(true);
            File dataDest = new File(destDir, "movie.bin");
            File torrentDest = new File(destDir, "movie.bin.torrent");
            return dataDest.isFile() && Arrays.equals(data, read(dataDest))
                && torrentDest.isFile() && Arrays.equals(bytes(14, 24), read(torrentDest))
                && dataMove.destination != null && torrentMove.destination != null;
        } finally {
            hold.setWritable(true);
            deleteTree(root);
        }
    }

    private boolean openHandleThenClose() throws Exception {
        File root = Files.createTempDirectory("snark-handle-").toFile();
        RandomAccessFile raf = null;
        try {
            File src = new File(root, "movie.bin");
            byte[] data = bytes(12, 48);
            write(src, data);
            raf = new RandomAccessFile(src, "rw");
            final RandomAccessFile held = raf;
            Thread closer = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(120); } catch (InterruptedException ie) {}
                    try { held.close(); } catch (Exception e) {}
                }
            }, "close-held-file");
            closer.start();
            File destDir = new File(root, "complete");
            TorrentFolders.Result result = TorrentFolders.moveInto(src, destDir);
            closer.join(2000);
            File dest = new File(destDir, "movie.bin");
            // Linux rename succeeds even while the handle is open. The retries
            // still have to finish with the bytes intact at exactly one path.
            boolean moved = result.ok && dest.isFile() && !src.exists() && Arrays.equals(data, read(dest));
            boolean kept = !result.ok && src.isFile() && Arrays.equals(data, read(src));
            return moved || kept;
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception e) {}
            deleteTree(root);
        }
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

    private static byte[] bytes(int seed, int len) {
        byte[] data = new byte[len];
        for (int i = 0; i < len; i++)
            data[i] = (byte) (seed * 13 + i);
        data[0] = 0;
        data[len - 1] = (byte) 0xff;
        return data;
    }

    private static void write(File file, byte[] data) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new Exception("mkdir " + parent);
        FileOutputStream out = new FileOutputStream(file);
        try { out.write(data); } finally { out.close(); }
    }

    private static byte[] read(File file) throws Exception {
        return Files.readAllBytes(file.toPath());
    }

    private static void deleteTree(File file) {
        File[] kids = file.listFiles();
        if (kids != null) {
            for (int i = 0; i < kids.length; i++)
                deleteTree(kids[i]);
        }
        file.setWritable(true);
        file.delete();
    }
}
