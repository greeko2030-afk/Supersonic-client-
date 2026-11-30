package net.kdt.pojavlaunch.supersonic;

import android.util.Log;

import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * "Optimize storage now": finds the same mod jar in more than one place (several instances, or an
 * instance and the shared library) and replaces the extra copies with shortcuts to one shared copy.
 * Then it removes the shared jars that no instance uses any more.
 *
 * Mods that exist only once are not touched: sharing them would not save anything.
 * Every method blocks, call it from a background thread (the async helpers do that).
 */
public final class SharedModOptimizer {
    private static final String TAG = "SharedModOptimizer";

    public interface Callback {
        void done(String text);
    }

    private SharedModOptimizer() { }

    private static final class Copy {
        File file;
        File dir;
        String baseName;
        boolean disabled;
        boolean allowShortcut;
        long size;
    }

    // ================================================================== public API

    /** Optimizes in the background and gives a report. */
    public static void runAsync(final Callback callback) {
        Thread thread = new Thread(() -> {
            String report;
            try {
                report = optimizeAll();
            } catch (Throwable t) {
                Log.e(TAG, "Optimizing failed", t);
                report = "Optimizing failed: " + t.getMessage();
            }
            callback.done(report);
        }, "SharedModOptimizer");
        thread.setDaemon(true);
        thread.start();
    }

    /** Reads the numbers in the background (for the summary line in the settings). */
    public static void statsAsync(final Callback callback) {
        Thread thread = new Thread(() -> {
            String text;
            try {
                text = statsText();
            } catch (Throwable t) {
                text = "";
            }
            callback.done(text);
        }, "SharedModStats");
        thread.setDaemon(true);
        thread.start();
    }

    // ================================================================== work

    private static List<SupersonicProfile> instances() {
        LauncherProfiles.load();
        List<SupersonicProfile> list = new ArrayList<>();
        if (LauncherProfiles.mainProfileJson == null) return list;
        Set<String> folders = new HashSet<>();
        for (String key : new ArrayList<>(LauncherProfiles.mainProfileJson.profiles.keySet())) {
            SupersonicProfile profile = SupersonicProfile.of(key);
            if (profile == null || !profile.supportsMods()) continue;
            if (folders.add(profile.modsDir().getAbsolutePath())) list.add(profile);
        }
        return list;
    }

    private static List<File> modsDirs(List<SupersonicProfile> instances) {
        List<File> dirs = new ArrayList<>();
        for (SupersonicProfile profile : instances) dirs.add(profile.modsDir());
        return dirs;
    }

    public static String statsText() {
        SharedModLibrary.Stats stats = SharedModLibrary.stats(modsDirs(instances()));
        if (stats.libraryFiles == 0 && stats.links == 0) {
            return "Nothing is shared yet.";
        }
        return "Shared library: " + stats.libraryFiles + " mod file(s), "
                + SharedModLibrary.formatBytes(stats.libraryBytes) + " used by " + stats.links
                + " shortcut(s). Space saved: " + SharedModLibrary.formatBytes(stats.savedBytes()) + ".";
    }

    static synchronized String optimizeAll() throws IOException {
        List<SupersonicProfile> instances = instances();
        if (instances.isEmpty()) return "There are no instances with mods yet.";

        // 1) Find every normal jar, grouped by its content
        Map<String, List<Copy>> groups = new LinkedHashMap<>();
        int skippedInstances = 0;
        for (SupersonicProfile profile : instances) {
            File dir = profile.modsDir();
            File[] files = dir.listFiles();
            if (files == null) continue;
            boolean allowShortcut = SupersonicProfile.LOADER_FABRIC.equals(profile.loader);
            if (SharedModLibrary.probeMode(dir, allowShortcut) == SharedModLibrary.Mode.COPY) {
                skippedInstances++; // sharing is not possible for this instance: it keeps its files
                continue;
            }
            for (File file : files) {
                String name = file.getName();
                boolean disabled = name.endsWith(".jar.disabled");
                if (!disabled && !name.endsWith(".jar")) continue;
                if (SharedModLibrary.isManagedByLauncher(name)) continue; // patched in place by other features
                if (!file.isFile() || SharedModLibrary.isSymlink(file)) continue; // already shared
                Copy copy = new Copy();
                copy.file = file;
                copy.dir = dir;
                copy.disabled = disabled;
                copy.baseName = disabled ? name.substring(0, name.length() - ".disabled".length()) : name;
                copy.allowShortcut = allowShortcut;
                copy.size = file.length();
                String hash;
                try {
                    hash = SharedModLibrary.sha1(file);
                } catch (IOException e) {
                    continue;
                }
                List<Copy> list = groups.get(hash);
                if (list == null) {
                    list = new ArrayList<>();
                    groups.put(hash, list);
                }
                list.add(copy);
            }
        }

        // 2) Replace duplicates by shortcuts
        int converted = 0;
        long freed = 0;
        for (Map.Entry<String, List<Copy>> entry : groups.entrySet()) {
            List<Copy> copies = entry.getValue();
            boolean inLibrary = SharedModLibrary.findInLibrary(entry.getKey()) != null;
            if (copies.size() < 2 && !inLibrary) continue; // a mod that exists only once gains nothing
            File shared = SharedModLibrary.store(copies.get(0).file, entry.getKey());
            for (Copy copy : copies) {
                try {
                    SharedModLibrary.place(shared, copy.dir, copy.baseName, copy.allowShortcut, copy.disabled);
                    converted++;
                    freed += copy.size;
                } catch (IOException e) {
                    Log.w(TAG, "Could not share " + copy.file + ": " + e.getMessage());
                }
            }
        }

        // 3) Remove shared jars that nothing uses
        long[] removed = SharedModLibrary.deleteUnused(modsDirs(instances));

        // 4) Report
        SharedModLibrary.Stats stats = SharedModLibrary.stats(modsDirs(instances));
        StringBuilder report = new StringBuilder();
        report.append(String.format(Locale.US, "%d mod file(s) replaced by shortcuts.\n", converted));
        report.append("Copies removed: ").append(SharedModLibrary.formatBytes(freed)).append("\n");
        if (removed[0] > 0) {
            report.append(String.format(Locale.US, "Unused shared files removed: %d (%s)\n",
                    removed[0], SharedModLibrary.formatBytes(removed[1])));
        }
        report.append("\nShared library: ").append(stats.libraryFiles).append(" mod file(s), ")
                .append(SharedModLibrary.formatBytes(stats.libraryBytes)).append(", used by ")
                .append(stats.links).append(" shortcut(s).\n");
        report.append("Space saved: ").append(SharedModLibrary.formatBytes(stats.savedBytes()));
        if (skippedInstances > 0) {
            report.append(String.format(Locale.US, "\n\n%d instance(s) keep their normal files: their mod loader cannot use "
                    + "shortcuts on this phone.", skippedInstances));
        }
        if (converted == 0 && removed[0] == 0) {
            report.append("\n\nNothing to optimize: no mod file exists more than once.");
        }
        return report.toString();
    }
}
