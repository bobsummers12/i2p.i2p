package org.klomp.snark.web;

/*
 * Released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Collections;

/**
 * Details, file, and .torrent lookup after data or metadata has moved.
 *
 *   javac --release 17 -d /tmp/i2psnark-res \
 *     apps/i2psnark/java/src/org/klomp/snark/web/TorrentResources.java \
 *     apps/i2psnark/java/test/org/klomp/snark/web/TorrentResourcesTest.java
 *   java -cp /tmp/i2psnark-res org.klomp.snark.web.TorrentResourcesTest
 */
public class TorrentResourcesTest {
    private int passed;
    private int failed;

    public static void main(String[] args) throws Exception {
        TorrentResourcesTest test = new TorrentResourcesTest();
        test.check("details and file paths resolve to moved data, not the old data directory", test.movedData());
        test.check("torrent link resolves to the moved .torrent file", test.movedTorrent());
        test.check("path traversal and unregistered files are rejected", test.rejectsTraversal());
        test.check("comments lookup uses the moved directory that still exists", test.detailsDirectoryExists());
        test.check("a torrent name containing two dots still resolves", test.dotsInName());
        test.check("a real parent segment is rejected", test.parentSegmentRejected());
        if (test.failed > 0) {
            System.err.println(test.failed + " failed, " + test.passed + " passed");
            System.exit(1);
        }
        System.out.println("OK " + test.passed + " checks");
    }

    private boolean movedData() throws Exception {
        File root = Files.createTempDirectory("snark-res-").toFile();
        try {
            File oldDir = new File(root, "data/album");
            File newDir = new File(root, "complete/album");
            write(new File(newDir, "track.bin"), new byte[] { 1, 2, 3 });
            File torrent = new File(root, "done/album.torrent");
            write(torrent, new byte[] { 9 });
            TorrentResources.Registered reg = new TorrentResources.Registered("album", newDir, torrent);
            File details = TorrentResources.resolve("/album/", Collections.singletonList(reg));
            File file = TorrentResources.resolve("/album/track.bin", Collections.singletonList(reg));
            File old = TorrentResources.resolve("/album/track.bin", Collections.singletonList(
                new TorrentResources.Registered("album", oldDir, torrent)));
            boolean detailsMoved = details != null && details.getCanonicalFile().equals(newDir.getCanonicalFile());
            boolean fileMoved = file != null && file.isFile() && file.getCanonicalFile().equals(new File(newDir, "track.bin").getCanonicalFile());
            boolean oldMissing = old == null || !old.exists();
            return detailsMoved && fileMoved && oldMissing;
        } finally {
            deleteTree(root);
        }
    }

    private boolean movedTorrent() throws Exception {
        File root = Files.createTempDirectory("snark-tor-").toFile();
        try {
            File data = new File(root, "complete/album");
            data.mkdirs();
            File moved = new File(root, "done/album.torrent");
            write(moved, new byte[] { 4, 5 });
            File stale = new File(root, "data/album.torrent");
            TorrentResources.Registered reg = new TorrentResources.Registered("album", data, moved);
            File found = TorrentResources.resolve("/album.torrent", Collections.singletonList(reg));
            return found != null && found.getCanonicalFile().equals(moved.getCanonicalFile()) && !stale.exists();
        } finally {
            deleteTree(root);
        }
    }

    private boolean rejectsTraversal() throws Exception {
        File root = Files.createTempDirectory("snark-trav-").toFile();
        try {
            File data = new File(root, "complete/album");
            write(new File(data, "track.bin"), new byte[] { 1 });
            File secret = new File(root, "secret.txt");
            write(secret, new byte[] { 2 });
            TorrentResources.Registered reg = new TorrentResources.Registered("album", data, null);
            File escape = TorrentResources.resolve("/album/../../secret.txt", Collections.singletonList(reg));
            File other = TorrentResources.resolve("/secret.txt", Collections.singletonList(reg));
            File outside = TorrentResources.resolve("/album/../secret.txt", Collections.singletonList(reg));
            return escape == null && other == null && outside == null;
        } finally {
            deleteTree(root);
        }
    }

    private boolean detailsDirectoryExists() throws Exception {
        File root = Files.createTempDirectory("snark-details-").toFile();
        try {
            File moved = new File(root, "complete/album");
            write(new File(moved, "track.bin"), new byte[] { 7 });
            TorrentResources.Registered reg = new TorrentResources.Registered("album", moved, null);
            File details = TorrentResources.resolve("/album/", Collections.singletonList(reg));
            // The details page, comments, and file listing require this directory to exist.
            return details != null && details.isDirectory() && TorrentResources.inside(moved, details);
        } finally {
            deleteTree(root);
        }
    }

    private boolean dotsInName() throws Exception {
        File root = Files.createTempDirectory("snark-dots-").toFile();
        try {
            File data = new File(root, "complete/Movie..2025");
            write(new File(data, "clip.bin"), new byte[] { 3 });
            TorrentResources.Registered reg = new TorrentResources.Registered("Movie..2025", data, null);
            File details = TorrentResources.resolve("/Movie..2025/", Collections.singletonList(reg));
            File encoded = TorrentResources.resolve("/Movie..2025/", Collections.singletonList(reg));
            return details != null && details.isDirectory() && encoded != null;
        } finally {
            deleteTree(root);
        }
    }

    private boolean parentSegmentRejected() throws Exception {
        File root = Files.createTempDirectory("snark-parent-").toFile();
        try {
            File data = new File(root, "complete/album");
            write(new File(data, "track.bin"), new byte[] { 1 });
            TorrentResources.Registered reg = new TorrentResources.Registered("album", data, null);
            return TorrentResources.resolve("/album/../album/track.bin", Collections.singletonList(reg)) == null
                && TorrentResources.resolve("/album/./track.bin", Collections.singletonList(reg)) == null;
        } finally {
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

    private static void write(File file, byte[] data) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new Exception("mkdir " + parent);
        FileOutputStream out = new FileOutputStream(file);
        try { out.write(data); } finally { out.close(); }
    }

    private static void deleteTree(File file) {
        File[] kids = file.listFiles();
        if (kids != null) {
            for (int i = 0; i < kids.length; i++)
                deleteTree(kids[i]);
        }
        file.delete();
    }
}
