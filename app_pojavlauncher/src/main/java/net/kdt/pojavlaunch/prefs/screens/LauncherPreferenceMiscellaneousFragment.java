package net.kdt.pojavlaunch.prefs.screens;

import android.content.pm.PackageManager;
import android.os.Bundle;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.Preference;

import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.supersonic.SharedModOptimizer;
import net.kdt.pojavlaunch.supersonic.SupersonicRepoMods;
import net.kdt.pojavlaunch.utils.GLInfoUtils;

public class LauncherPreferenceMiscellaneousFragment extends LauncherPreferenceFragment {
    @Override
    public void onCreatePreferences(Bundle b, String str) {
        addPreferencesFromResource(R.xml.pref_misc);
        Preference driverPreference = requirePreference("zinkPreferSystemDriver");
        PackageManager packageManager = driverPreference.getContext().getPackageManager();
        boolean supportsTurnip = Tools.checkVulkanSupport(packageManager) && GLInfoUtils.getGlInfo().isAdreno();
        driverPreference.setVisible(supportsTurnip);
        setupRepoModsCheck();
        setupSharedMods();
    }

    /** Low storage footprint: shows how much space is saved and has the "Optimize storage now" button. */
    private void setupSharedMods() {
        final Preference optimize = requirePreference("supersonic_shared_mods_optimize");
        final CharSequence idleSummary = optimize.getSummary();
        refreshSharedStats(optimize, idleSummary);
        optimize.setOnPreferenceClickListener(preference -> {
            preference.setEnabled(false);
            preference.setSummary("Optimizing...");
            SharedModOptimizer.runAsync(report -> Tools.runOnUiThread(() -> {
                preference.setEnabled(true);
                refreshSharedStats(preference, idleSummary);
                if(!isAdded()) return;
                new AlertDialog.Builder(requireContext())
                        .setTitle("Low storage footprint")
                        .setMessage(report)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }));
            return true;
        });
    }

    private void refreshSharedStats(Preference preference, CharSequence idleSummary) {
        SharedModOptimizer.statsAsync(text -> Tools.runOnUiThread(() -> {
            if(!isAdded()) return;
            preference.setSummary(text.isEmpty() ? idleSummary : idleSummary + "\n" + text);
        }));
    }

    /** The button checks the mod repository now and shows what happened with every mod. */
    private void setupRepoModsCheck() {
        Preference check = requirePreference("supersonic_repo_mods_check");
        final CharSequence idleSummary = check.getSummary();
        check.setOnPreferenceClickListener(preference -> {
            preference.setEnabled(false);
            preference.setSummary("Checking...");
            SupersonicRepoMods.checkNow(report -> Tools.runOnUiThread(() -> {
                preference.setEnabled(true);
                preference.setSummary(idleSummary);
                if(!isAdded()) return;
                new AlertDialog.Builder(requireContext())
                        .setTitle("Supersonic mods")
                        .setMessage(report)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }));
            return true;
        });
    }
}
