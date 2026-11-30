package net.kdt.pojavlaunch.supersonic;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.prefs.LauncherPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Low storage footprint: every mod jar is stored ONCE in a shared library, and the instances only
 * get a shortcut to it instead of their own copy.
 *
 * The library is a folder: &lt;game home&gt;/shared/mods/&lt;sha1&gt;.jar . The same jar content always has the
 * same name, so it can never be stored twice.
 *
 * A mod in an instance can be one of these:
 *  - SYMLINK:  a real symbolic link (a file shortcut of the file system). The game and every
 *              other part of the launcher see a normal ".jar" file. Android does NOT allow
 *              symbolic links on its shared storage (where the game folder is) on most phones,
 *              so this is only used when the phone allows it (it is tested, never assumed).
 *  - SHORTCUT: a tiny text file "name.jar.link" with the path of the shared jar. Fabric never
 *              loads it by itself (it is not a ".jar"), so the launcher gives the paths of all
 *              shortcuts to Fabric at launch (-Dfabric.addMods=...). Only used for Fabric.
 *  - COPY:     a normal copy. This is the old behaviour and it is used when the two ways above are
 *              not possible, so nothing can break.
 *
 * Enable/disable works the same for all of them by renaming the file with ".disabled".
 */
public final class SharedModLibrary {
    private static final String TAG = "SharedModLibrary";

    /** Preference key of the on/off switch (default: on). */
    public static final String PREF_KEY = "supersonic_shared_mods";

    private static final String SHORTCUT_SUFFIX = ".link";
    private static final String DISABLED_SUFFIX = ".disabled";
    private static final long GC_MIN_AGE_MS = 10 * 60 * 1000L; // never delete a file that is brand new

    public enum Mode { SYMLINK, SHORTCUT, COPY }

    /** What a shortcut file says. */
    public static final class Shortcut {
        public final File file;       // the shortcut file itself
        public final File jar;        // the shared jar, null when it is missing
        public final String sha1;
        public final String modFileName; // for example "sodium.jar"
        public final boolean disabled;

        Shortcut(File file, File jar, String sha1, String modFileName, boolean disabled) {
            this.file = file;
            this.jar = jar;
            this.sha1 = sha1;
            this.modFileName = modFileName;
            this.disabled = disabled;
        }
    }

    public static final class Stats {
        public int libraryFiles;
        public long libraryBytes;
        public int links;
        public long linkedBytes;

        /** What the instances would need without sharing, minus what the library needs. */
        public long savedBytes() {
            return Math.max(0, linkedBytes - libraryBytes);
        }
    }

    private static volatile boolean sSymlinkUnsupported = false;

    private SharedModLibrary() { }

    // ================================================================== settings / folders

    public static boolean isEnabled() {
        return LauncherPreferences.DEFAULT_PREF == null
                || LauncherPreferences.DEFAULT_PREF.getBoolean(PREF_KEY, true);
    }

    public static File libraryDir() {
        return new File(Tools.DIR_GAME_HOME, "shared" + File.separator + "mods");
    }

    // ================================================================== the library

    public static String sha1(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[32768];
            int read;
            while ((read = in.read(buffer)) > 0) digest.update(buffer, 0, read);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** The shared jar with this content hash, or null when it is not in the library. */
    public static File findInLibrary(String sha1) {
        if (sha1 == null || sha1.length() != 40) return null;
        File file = new File(libraryDir(), sha1.toLowerCase(Locale.ROOT) + ".jar");
        return file.isFile() ? file : null;
    }

    /** Copies a jar into the library (only when it is not there yet) and returns the shared file. */
    public static File store(File source, String knownSha1) throws IOException {
        String hash = knownSha1 != null && knownSha1.length() == 40 ? knownSha1.toLowerCase(Locale.ROOT) : sha1(source);
        File existing = findInLibrary(hash);
        if (existing != null) return existing;

        File dir = libraryDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File target = new File(dir, hash + ".jar");
        File temp = new File(dir, "." + hash + ".part");
        copyFile(source, temp);
        if (!temp.renameTo(target)) {
            deleteQuietly(temp);
            throw new IOException("Cannot save " + target);
        }
        return target;
    }

    /** Moves a freshly downloaded jar into the library. Returns the shared file. */
    public static File adoptDownloaded(File downloaded, String knownSha1) throws IOException {
        String hash = knownSha1 != null && knownSha1.length() == 40 ? knownSha1.toLowerCase(Locale.ROOT) : sha1(downloaded);
        File existing = findInLibrary(hash);
        if (existing != null) {
            deleteQuietly(downloaded);
            return existing;
        }
        File dir = libraryDir();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File target = new File(dir, hash + ".jar");
        if (!downloaded.renameTo(target)) {
            File temp = new File(dir, "." + hash + ".part");
            copyFile(downloaded, temp);
            deleteQuietly(downloaded);
            if (!temp.renameTo(target)) {
                deleteQuietly(temp);
                throw new IOException("Cannot save " + target);
            }
        }
        return target;
    }

    // ================================================================== putting a mod into an instance

    /**
     * What can be used in this mods folder, in order of preference. It is tested, not guessed.
     *
     * @param allowShortcut true for Fabric instances (the only loader that gets the shortcut paths)
     * @return COPY when sharing is not possible here (then the caller must keep its normal copy)
     */
    public static Mode probeMode(File modsDir, boolean allowShortcut) {
        if (!sSymlinkUnsupported) {
            File probe = new File(modsDir, ".supersonic-link-probe");
            try {
                if (!modsDir.isDirectory() && !modsDir.mkdirs()) throw new IOException("no folder");
                deleteQuietly(probe);
                Os.symlink(modsDir.getAbsolutePath(), probe.getAbsolutePath());
                deleteQuietly(probe);
                return Mode.SYMLINK;
            } catch (ErrnoException | IOException e) {
                deleteQuietly(probe);
                sSymlinkUnsupported = true;
                Log.i(TAG, "Symbolic links are not possible in " + modsDir + ": " + e.getMessage());
            }
        }
        return allowShortcut ? Mode.SHORTCUT : Mode.COPY;
    }

    /**
     * Puts a shared jar into an instance as a link (or a copy when nothing else works).
     * The new entry is created first and replaces the old one in one step, so a mod is never missing.
     *
     * @param fileName name of the mod, for example "sodium-fabric-0.5.8.jar" (without ".disabled")
     * @return the file that was created in the mods folder
     */
    public static File place(File sharedJar, File modsDir, String fileName, boolean allowShortcut,
                             boolean disabled) throws IOException {
        if (!modsDir.isDirectory() && !modsDir.mkdirs()) throw new IOException("Cannot create " + modsDir);
        Mode mode = probeMode(modsDir, allowShortcut);

        String finalName = (mode == Mode.SHORTCUT ? fileName + SHORTCUT_SUFFIX : fileName)
                + (disabled ? DISABLED_SUFFIX : "");
        File finalFile = new File(modsDir, finalName);
        File temp = new File(modsDir, "." + finalName + ".new");
        deleteQuietly(temp);
        try {
            switch (mode) {
                case SYMLINK:
                    try {
                        Os.symlink(sharedJar.getAbsolutePath(), temp.getAbsolutePath());
                    } catch (ErrnoException e) {
                        throw new IOException("Cannot create a link: " + e.getMessage(), e);
                    }
                    break;
                case SHORTCUT:
                    writeShortcut(temp, sharedJar);
                    break;
                default:
                    copyFile(sharedJar, temp);
            }
            if (!temp.renameTo(finalFile)) throw new IOException("Cannot create " + finalFile);
        } catch (IOException e) {
            deleteQuietly(temp);
            throw e;
        }

        // Remove every other form of the same mod (an old copy, an old shortcut...)
        for (File variant : variants(modsDir, fileName)) {
            if (!variant.equals(finalFile)) deleteQuietly(variant);
        }
        return finalFile;
    }

    /**
     * Puts a jar that is already on the phone (for example the cache of the Supersonic mod
     * repository) into an instance as a shared mod.
     *
     * @param targetName file name in the mods folder, may end with ".disabled"
     * @return false when sharing is not possible here: the caller then makes a normal copy
     */
    public static boolean installFromFile(File source, File modsDir, String targetName, boolean allowShortcut)
            throws IOException {
        if (isManagedByLauncher(targetName)) return false;
        if (probeMode(modsDir, allowShortcut) == Mode.COPY) return false;
        boolean disabled = targetName.endsWith(DISABLED_SUFFIX);
        String base = disabled ? targetName.substring(0, targetName.length() - DISABLED_SUFFIX.length()) : targetName;
        File shared = store(source, null);
        place(shared, modsDir, base, allowShortcut, disabled);
        return true;
    }

    /**
     * Mods that other parts of the launcher change in place (VulkanMod is patched for Android) must
     * stay normal files, because those parts only look for normal ".jar" files.
     */
    public static boolean isManagedByLauncher(String fileName) {
        return fileName != null && fileName.toLowerCase(Locale.ROOT).contains("vulkanmod");
    }

    // ================================================================== names

    public static boolean isShortcutName(String name) {
        return name.endsWith(SHORTCUT_SUFFIX) || name.endsWith(SHORTCUT_SUFFIX + DISABLED_SUFFIX);
    }

    public static boolean isShortcut(File file) {
        return isShortcutName(file.getName());
    }

    /** "sodium.jar.link.disabled" -> "sodium.jar", "sodium.jar.disabled" -> "sodium.jar". */
    public static String modFileName(String name) {
        if (name.endsWith(DISABLED_SUFFIX)) name = name.substring(0, name.length() - DISABLED_SUFFIX.length());
        if (name.endsWith(SHORTCUT_SUFFIX)) name = name.substring(0, name.length() - SHORTCUT_SUFFIX.length());
        return name;
    }

    /** The name of a mod file after it is turned on or off. Works for jars and for shortcuts. */
    public static String toggledName(String name, boolean enabled) {
        if (enabled) {
            return name.endsWith(DISABLED_SUFFIX)
                    ? name.substring(0, name.length() - DISABLED_SUFFIX.length()) : name;
        }
        if (name.endsWith(DISABLED_SUFFIX)) return name;
        return name.endsWith(".jar") || name.endsWith(SHORTCUT_SUFFIX) ? name + DISABLED_SUFFIX : name;
    }

    private static List<File> variants(File dir, String fileName) {
        List<File> list = new ArrayList<>();
        list.add(new File(dir, fileName));
        list.add(new File(dir, fileName + DISABLED_SUFFIX));
        list.add(new File(dir, fileName + SHORTCUT_SUFFIX));
        list.add(new File(dir, fileName + SHORTCUT_SUFFIX + DISABLED_SUFFIX));
        return list;
    }

    /**
     * The existing file of a mod, whatever form it has (jar, link or shortcut).
     * When nothing exists, the normal jar path is returned (its exists() is false).
     */
    public static File existingModFile(File dir, String name, boolean disabled) {
        String suffix = disabled ? DISABLED_SUFFIX : "";
        File jar = new File(dir, name + suffix);
        if (jar.exists()) return jar;
        File shortcut = new File(dir, name + SHORTCUT_SUFFIX + suffix);
        return shortcut.exists() ? shortcut : jar;
    }

    /** Removes the shortcut forms of a mod (used before a normal copy is made). */
    public static void deleteShortcutVariants(File dir, String name) {
        deleteQuietly(new File(dir, name + SHORTCUT_SUFFIX));
        deleteQuietly(new File(dir, name + SHORTCUT_SUFFIX + DISABLED_SUFFIX));
    }

    // ================================================================== shortcut files

    private static void writeShortcut(File shortcutFile, File sharedJar) throws IOException {
        String name = sharedJar.getName();
        String hash = name.length() == 44 && name.endsWith(".jar") ? name.substring(0, 40) : sha1(sharedJar);
        String text = "# Supersonic Client shared mod. This is a shortcut, not a copy.\n"
                + "path=" + sharedJar.getAbsolutePath() + "\n"
                + "sha1=" + hash + "\n"
                + "size=" + sharedJar.length() + "\n";
        try (OutputStream out = new FileOutputStream(shortcutFile)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Reads a shortcut file. Returns null when the file cannot be read. */
    public static Shortcut readShortcut(File file) {
        if (!isShortcut(file) || !file.isFile()) return null;
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                bytes.write(buffer, 0, read);
                if (bytes.size() > 16 * 1024) return null; // not one of our files
            }
            String path = null;
            String hash = null;
            for (String line : bytes.toString("UTF-8").split("\n")) {
                int equals = line.indexOf('=');
                if (equals <= 0 || line.startsWith("#")) continue;
                String key = line.substring(0, equals).trim();
                String value = line.substring(equals + 1).trim();
                if (key.equals("path")) path = value;
                else if (key.equals("sha1")) hash = value;
            }
            File jar = path == null ? null : new File(path);
            if (jar == null || !jar.isFile()) jar = findInLibrary(hash); // the library may have moved
            return new Shortcut(file, jar, hash, modFileName(file.getName()), file.getName().endsWith(DISABLED_SUFFIX));
        } catch (IOException e) {
            return null;
        }
    }

    public static String shortcutSha1(File file) {
        Shortcut shortcut = readShortcut(file);
        return shortcut == null ? null : shortcut.sha1;
    }

    /** The shared jar behind a shortcut, or null. */
    public static File shortcutJar(File file) {
        Shortcut shortcut = readShortcut(file);
        return shortcut == null ? null : shortcut.jar;
    }

    public static List<Shortcut> shortcuts(File modsDir) {
        List<Shortcut> list = new ArrayList<>();
        File[] files = modsDir.listFiles();
        if (files == null) return list;
        for (File file : files) {
            if (!isShortcut(file)) continue;
            Shortcut shortcut = readShortcut(file);
            if (shortcut != null) list.add(shortcut);
        }
        return list;
    }

    /** Names (like "sodium.jar") of the enabled shared mods that are shortcut files. */
    public static List<String> enabledSharedNames(File modsDir) {
        List<String> names = new ArrayList<>();
        for (Shortcut shortcut : shortcuts(modsDir)) {
            if (!shortcut.disabled) names.add(shortcut.modFileName);
        }
        return names;
    }

    // ================================================================== launch

    /**
     * JVM arguments that make Fabric load the enabled shortcut mods of an instance.
     * Empty when the instance has none. Real links and copies need nothing: they are normal jars.
     */
    public static List<String> launchJvmArgs(File gameDir) {
        List<String> args = new ArrayList<>();
        StringBuilder paths = new StringBuilder();
        for (Shortcut shortcut : shortcuts(new File(gameDir, "mods"))) {
            if (shortcut.disabled) continue;
            if (shortcut.jar == null) {
                Log.w(TAG, "The shared mod " + shortcut.modFileName + " is missing from the library");
                continue;
            }
            if (paths.length() > 0) paths.append(File.pathSeparatorChar);
            paths.append(shortcut.jar.getAbsolutePath());
        }
        if (paths.length() > 0) args.add("-Dfabric.addMods=" + paths);
        return args;
    }

    // ================================================================== stats and cleanup

    public static boolean isSymlink(File file) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(file.getAbsolutePath()).st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    public static Stats stats(Collection<File> modsDirs) {
        Stats stats = new Stats();
        File[] library = libraryDir().listFiles();
        if (library != null) {
            for (File file : library) {
                if (file.isFile() && file.getName().endsWith(".jar") && !file.getName().startsWith(".")) {
                    stats.libraryFiles++;
                    stats.libraryBytes += file.length();
                }
            }
        }
        for (File dir : modsDirs) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File file : files) {
                if (isShortcut(file)) {
                    Shortcut shortcut = readShortcut(file);
                    if (shortcut != null && shortcut.jar != null) {
                        stats.links++;
                        stats.linkedBytes += shortcut.jar.length();
                    }
                } else if (isSymlink(file) && file.isFile()) {
                    stats.links++;
                    stats.linkedBytes += file.length();
                }
            }
        }
        return stats;
    }

    /**
     * Deletes the shared jars that no instance uses any more.
     * Files younger than 10 minutes are kept, because they may just be getting linked.
     *
     * @return {number of files, number of bytes}
     */
    public static long[] deleteUnused(Collection<File> modsDirs) {
        Set<String> used = new HashSet<>();
        for (File dir : modsDirs) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File file : files) {
                if (isShortcut(file)) {
                    Shortcut shortcut = readShortcut(file);
                    if (shortcut != null && shortcut.sha1 != null) used.add(shortcut.sha1.toLowerCase(Locale.ROOT) + ".jar");
                } else if (isSymlink(file)) {
                    try {
                        used.add(new File(Os.readlink(file.getAbsolutePath())).getName());
                    } catch (ErrnoException ignored) { }
                }
            }
        }
        long count = 0;
        long bytes = 0;
        File[] library = libraryDir().listFiles();
        if (library == null) return new long[]{0, 0};
        long now = System.currentTimeMillis();
        for (File file : library) {
            String name = file.getName();
            if (!file.isFile() || name.startsWith(".") || !name.endsWith(".jar")) continue;
            if (used.contains(name) || now - file.lastModified() < GC_MIN_AGE_MS) continue;
            long size = file.length();
            if (file.delete()) {
                count++;
                bytes += size;
            }
        }
        return new long[]{count, bytes};
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    // ================================================================== small helpers

    private static void copyFile(File source, File target) throws IOException {
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[32768];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        } catch (IOException e) {
            deleteQuietly(target);
            throw e;
        }
    }

    private static void deleteQuietly(File file) {
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
