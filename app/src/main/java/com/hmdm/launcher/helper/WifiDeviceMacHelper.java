/*
 * ALL MDM: connects to the Wi-Fi network configured in the web panel using the device (factory) MAC.
 *
 * Android only lets a device owner change the MAC randomization of networks it created itself,
 * so a network with the same name saved by the user or by enrollment has to be removed and
 * added again by the agent. Requires Android 13 (API 33).
 */
package com.hmdm.launcher.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;

import androidx.annotation.RequiresApi;

import com.hmdm.launcher.Const;
import com.hmdm.launcher.json.ServerConfig;
import com.hmdm.launcher.util.RemoteLogger;
import com.hmdm.launcher.util.Utils;

import java.util.ArrayList;
import java.util.List;

public class WifiDeviceMacHelper {

    private static final String PREFS = "all_wifi_device_mac";
    private static final String PREF_FINGERPRINT = "fingerprint";

    public static void apply(Context context, ServerConfig config) {
        if (config == null || !Boolean.TRUE.equals(config.getWifiDeviceMac())) {
            return;
        }
        String ssid = trim(config.getWifiSsid());
        if (ssid.isEmpty()) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            log(context, Const.LOG_INFO, "Wi-Fi device MAC: requires Android 13 or newer, set it manually");
            return;
        }
        if (!Utils.isDeviceOwner(context)) {
            log(context, Const.LOG_WARN, "Wi-Fi device MAC: the agent is not the device owner");
            return;
        }
        try {
            replaceNetwork(context, ssid, trim(config.getWifiPassword()), trim(config.getWifiSecurityType()));
        } catch (Exception e) {
            log(context, Const.LOG_WARN, "Wi-Fi device MAC: failed for " + ssid + ": " + e.getMessage());
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static void replaceNetwork(Context context, String ssid, String password, String type) {
        // Check everything before touching the saved network, so bad input never removes it
        WifiConfiguration network = new WifiConfiguration();
        network.SSID = "\"" + ssid + "\"";
        if (type.equals("NONE")) {
            network.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN);
        } else if (type.isEmpty() || type.equals("WPA")) {
            if (password.matches("[0-9A-Fa-f]{64}")) {
                network.preSharedKey = password;
            } else if (password.length() >= 8 && password.length() <= 63) {
                network.preSharedKey = "\"" + password + "\"";
            } else {
                log(context, Const.LOG_WARN, "Wi-Fi device MAC: the WPA password must have 8 to 63 characters");
                return;
            }
            network.setSecurityParams(WifiConfiguration.SECURITY_TYPE_PSK);
        } else {
            log(context, Const.LOG_WARN, "Wi-Fi device MAC: security type " + type + " is not supported");
            return;
        }
        network.setMacRandomizationSetting(WifiConfiguration.RANDOMIZATION_NONE);

        WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String fingerprint = CryptoHelper.getSHA1String(ssid + "\n" + type + "\n" + password);

        List<Integer> ownIds = new ArrayList<>();
        for (WifiConfiguration own : wifiManager.getCallerConfiguredNetworks()) {
            ownIds.add(own.networkId);
            if (network.SSID.equals(own.SSID)
                    && own.getMacRandomizationSetting() == WifiConfiguration.RANDOMIZATION_NONE
                    && fingerprint.equals(prefs.getString(PREF_FINGERPRINT, null))) {
                return;     // Already applied
            }
        }

        // Remove the same network saved by someone else, otherwise Android rejects the change
        try {
            for (WifiConfiguration saved : wifiManager.getConfiguredNetworks()) {
                if (network.SSID.equals(saved.SSID) && !ownIds.contains(saved.networkId)) {
                    boolean removed = wifiManager.removeNetwork(saved.networkId);
                    log(context, Const.LOG_INFO, "Wi-Fi device MAC: removing the saved network " + ssid + ": " + removed);
                }
            }
        } catch (SecurityException e) {
            log(context, Const.LOG_WARN, "Wi-Fi device MAC: unable to list saved networks: " + e.getMessage());
        }

        WifiManager.AddNetworkResult result = wifiManager.addNetworkPrivileged(network);
        if (result.statusCode != WifiManager.AddNetworkResult.STATUS_SUCCESS) {
            log(context, Const.LOG_WARN, "Wi-Fi device MAC: unable to add " + ssid + ", status " + result.statusCode
                    + ". Forget the network on the device and update the configuration again");
            return;
        }
        wifiManager.enableNetwork(result.networkId, false);
        wifiManager.reconnect();
        prefs.edit().putString(PREF_FINGERPRINT, fingerprint).apply();
        log(context, Const.LOG_INFO, "Wi-Fi device MAC: network " + ssid + " configured with the device MAC");
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static void log(Context context, int level, String message) {
        RemoteLogger.log(context, level, message);
    }
}
