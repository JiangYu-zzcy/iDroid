// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Unpacks APK bundle/asset subtrees into the guest filesystem with world-readable/executable
 * modes so non-root guest processes can traverse and read them under guest access(2) checks.
 */
final class BundleAssets {
    private BundleAssets() { }

    interface ModeSetter {
        void chmod(File f, int mode) throws IOException;
    }

    static int install(File archive, String prefix, File to, boolean executableFiles) throws IOException {
        return install(archive, prefix, to, executableFiles, BundleAssets::setPosixMode);
    }

    /**
     * Copies every file entry under {@code prefix} from {@code archive} into {@code to},
     * returning the number of matching file entries.
     */
    static int install(File archive, String prefix, File to, boolean executableFiles, ModeSetter chmod)
            throws IOException {
        int files = 0;
        File root = to.getCanonicalFile();
        String rootPrefix = root.getPath() + File.separator;
        Set<File> verifiedDirs = new HashSet<>();
        try (ZipFile apk = new ZipFile(archive)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                File f = new File(to, e.getName().substring(prefix.length()));
                if (!f.getCanonicalPath().startsWith(rootPrefix)) continue;
                files++;
                File parent = f.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs())
                    throw new IOException("cannot create bundle directory: " + parent);
                ensureDirModes(parent, to, verifiedDirs, chmod);
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in, e.getSize());
                }
                int mode = (executableFiles || isMachO(bytes)) ? 0755 : 0644;
                if (f.exists() && f.length() == bytes.length
                        && Arrays.equals(bytes, readAll(f, bytes.length))) {
                    chmod.chmod(f, mode);
                    continue;
                }
                // A new file, not the old one written over: a process that has it mapped keeps its own.
                File fresh = new File(f.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                }
                chmod.chmod(fresh, mode);
                if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
            }
        }
        return files;
    }

    private static void ensureDirModes(File dir, File stopAt, Set<File> verifiedDirs, ModeSetter chmod)
            throws IOException {
        for (File cur = dir; cur != null; cur = cur.getParentFile()) {
            if (verifiedDirs.add(cur)) chmod.chmod(cur, 0755);
            if (cur.equals(stopAt)) break;
        }
    }

    private static void setPosixMode(File f, int mode) throws IOException {
        Set<PosixFilePermission> perms = EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ);
        if ((mode & 0111) != 0) {
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
        }
        Files.setPosixFilePermissions(f.toPath(), perms);
    }

    private static boolean isMachO(byte[] b) {
        if (b.length < 4) return false;
        int m = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        return m == 0xFEEDFACE || m == 0xCEFAEDFE || m == 0xFEEDFACF || m == 0xCFFAEDFE
                || m == 0xCAFEBABE || m == 0xBEBAFECA;
    }

    // A stamp miss compares multi-megabyte graphics files. Read straight into the
    // result when the size is right, but never require the hint to match or reserve
    // more than 8 MiB up front. A larger or growing file takes the old slow path.
    private static byte[] readAll(InputStream in, long size) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        if (size >= 0 && size <= (8 << 20)) {
            byte[] bytes = new byte[(int) size];
            for (int off = 0; off < bytes.length; ) {
                int n = in.read(bytes, off, bytes.length - off);
                if (n <= 0) return Arrays.copyOf(bytes, off);
                off += n;
            }
            int extra = in.read();
            if (extra < 0) return bytes;
            all.write(bytes);
            all.write(extra);
        }
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f, int size) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in, size);
        }
    }
}
