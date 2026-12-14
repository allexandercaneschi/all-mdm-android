/*
 * ALL MDM: registers on the device the Wi-Fi networks of the configuration, optionally using
 * the device (factory) MAC address.
 *
 * Android only lets a device owner change the MAC randomization of networks it created itself,
 * so a network with the same name saved by the user or by enrollment has to be removed and
 * added again by the agent. The factory MAC requires Android 13 (API 33).
 */
package com.hmdm.launcher.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;

import com.hmdm.launcher.Const;
import com.hmdm.launcher.json.DeviceInfo;
import com.hmdm.launcher.json.ServerConfig;
import com.hmdm.launcher.util.RemoteLogger;
import com.hmdm.launcher.util.Utils;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class WifiNetworksHelper {

    private static final String PREFS = "all_wifi_networks";
    private static final String PREF_FINGERPRINT = "fingerprint:";

    public static void apply(Context context, ServerConfig config) {
        if (config == null) {
            return;
        }
        List<ServerConfig.WifiNetwork> networks = networks(config);
        if (networks.isEmpty()) {
            return;
        }
        if (!Utils.isDeviceOwner(context)) {
            log(context, Const.LOG_WARN, "Wi-Fi: the agent is not the device owner");
            return;
        }
        WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean changed = false;
        for (ServerConfig.WifiNetwork network : networks) {
            try {
                changed |= applyNetwork(context, wifiManager, network);
            } catch (Exception e) {
                log(context, Const.LOG_WARN, "Wi-Fi: failed for " + network.getSsid() + ": " + e.getMessage());
            }
        }
        if (changed) {
            wifiManager.reconnect();
        }
    }

    /** Names of the networks saved on the device, or null if the agent is not allowed to list them. */
    public static List<DeviceInfo.SavedWifiNetwork> savedNetworkNames(Context context) {
        if (!Utils.isDeviceOwner(context)) {
            return null;
        }
        try {
            WifiManager wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
            if (configured == null) {
                return null;
            }
            Map<String, DeviceInfo.SavedWifiNetwork> found = new LinkedHashMap<>();
            for (WifiConfiguration c : configured) {
                String ssid = c.SSID;
                if (ssid == null || ssid.length() < 3 || !ssid.startsWith("\"") || !ssid.endsWith("\"")) {
                    continue;
                }
                ssid = ssid.substring(1, ssid.length() - 1);
                String type = securityType(c);
                // The same network may be listed once per security mode: the password one wins
                if (!found.containsKey(ssid) || !type.equals("NONE")) {
                    found.put(ssid, new DeviceInfo.SavedWifiNetwork(ssid, type));
                }
            }
            return new ArrayList<>(found.values());
        } catch (Exception e) {
            Log.w(Const.LOG_TAG, "Wi-Fi: unable to list saved networks: " + e.getMessage());
            return null;
        }
    }

    private static String securityType(WifiConfiguration c) {
        BitSet keys = c.allowedKeyManagement;
        if (keys.get(WifiConfiguration.KeyMgmt.WPA_EAP) || keys.get(WifiConfiguration.KeyMgmt.IEEE8021X)) {
            return "EAP";
        }
        if (keys.get(WifiConfiguration.KeyMgmt.WPA_PSK)
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && keys.get(WifiConfiguration.KeyMgmt.SAE))) {
            return "WPA";
        }
        return c.wepKeys != null && c.wepKeys.length > 0 && c.wepKeys[0] != null ? "WEP" : "NONE";
    }

    private static List<ServerConfig.WifiNetwork> networks(ServerConfig config) {
        if (config.getWifiNetworks() != null) {
            return config.getWifiNetworks();
        }
        // Panel 1.2.0 sends a single network, and only when the factory MAC is requested
        if (!Boolean.TRUE.equals(config.getWifiDeviceMac())) {
            return Collections.emptyList();
        }
        ServerConfig.WifiNetwork network = new ServerConfig.WifiNetwork();
        network.setSsid(config.getWifiSsid());
        network.setPassword(config.getWifiPassword());
        network.setSecurityType(config.getWifiSecurityType());
        network.setDeviceMac(true);
        return Collections.singletonList(network);
    }

    private static boolean applyNetwork(Context context, WifiManager wifiManager, ServerConfig.WifiNetwork wanted) {
        String ssid = trim(wanted.getSsid());
        String password = trim(wanted.getPassword());
        String type = trim(wanted.getSecurityType());
        if (ssid.isEmpty()) {
            return false;
        }

        // Check everything before touching the saved network, so bad input never removes it
        WifiConfiguration network = new WifiConfiguration();
        network.SSID = "\"" + ssid + "\"";
        if (type.equals("NONE")) {
            setOpen(network);
        } else if (type.isEmpty() || type.equals("WPA")) {
            if (password.matches("[0-9A-Fa-f]{64}")) {
                network.preSharedKey = password;
            } else if (password.length() >= 8 && password.length() <= 63) {
                network.preSharedKey = "\"" + password + "\"";
            } else {
                log(context, Const.LOG_WARN, "Wi-Fi: " + ssid + " skipped, the WPA password must have 8 to 63 characters");
                return false;
            }
            setPsk(network);
        } else {
            log(context, Const.LOG_INFO, "Wi-Fi: " + ssid + " skipped, security type " + type + " is not supported");
            return false;
        }

        boolean factoryMac = wanted.isDeviceMac() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU;
        if (factoryMac) {
            network.setMacRandomizationSetting(WifiConfiguration.RANDOMIZATION_NONE);
        } else if (wanted.isDeviceMac()) {
            log(context, Const.LOG_INFO, "Wi-Fi: " + ssid + ", the factory MAC requires Android 13, set it manually");
        }

        List<WifiConfiguration> saved = savedNetworks(context, wifiManager, network.SSID);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String fingerprint = CryptoHelper.getSHA1String(ssid + "\n" + type + "\n" + password + "\n" + factoryMac);
        String applied = prefs.getString(PREF_FINGERPRINT + ssid, null);

        if (!saved.isEmpty()) {
            if (fingerprint.equals(applied) && (!factoryMac || usesFactoryMac(saved))) {
                return false;   // Already applied
            }
            if (applied == null && !factoryMac) {
                // Saved by the user or by enrollment: keep it until the panel changes this network
                prefs.edit().putString(PREF_FINGERPRINT + ssid, fingerprint).apply();
                return false;
            }
        }

        // Android rejects a change to a network created by someone else: remove and add again
        for (WifiConfiguration old : saved) {
            boolean removed = wifiManager.removeNetwork(old.networkId);
            log(context, Const.LOG_INFO, "Wi-Fi: removing the saved network " + ssid + ": " + removed);
        }

        int networkId;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            WifiManager.AddNetworkResult result = wifiManager.addNetworkPrivileged(network);
            networkId = result.statusCode == WifiManager.AddNetworkResult.STATUS_SUCCESS ? result.networkId : -1;
        } else {
            networkId = wifiManager.addNetwork(network);
        }
        if (networkId == -1) {
            log(context, Const.LOG_WARN, "Wi-Fi: unable to add " + ssid
                    + ". Forget the network on the device and update the configuration again");
            return false;
        }
        wifiManager.enableNetwork(networkId, false);
        prefs.edit().putString(PREF_FINGERPRINT + ssid, fingerprint).apply();
        log(context, Const.LOG_INFO, "Wi-Fi: network " + ssid + " configured"
                + (factoryMac ? " with the device MAC" : ""));
        return true;
    }

    // Networks of this name already saved on the device, whoever created them
    private static List<WifiConfiguration> savedNetworks(Context context, WifiManager wifiManager, String quotedSsid) {
        List<WifiConfiguration> found = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        try {
            List<WifiConfiguration> all = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                all.addAll(wifiManager.getCallerConfiguredNetworks());
            }
            List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
            if (configured != null) {
                all.addAll(configured);
            }
            for (WifiConfiguration c : all) {
                if (quotedSsid.equals(c.SSID) && !ids.contains(c.networkId)) {
                    ids.add(c.networkId);
                    found.add(c);
                }
            }
        } catch (SecurityException e) {
            log(context, Const.LOG_WARN, "Wi-Fi: unable to list saved networks: " + e.getMessage());
        }
        return found;
    }

    private static boolean usesFactoryMac(List<WifiConfiguration> saved) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (WifiConfiguration c : saved) {
                if (c.getMacRandomizationSetting() == WifiConfiguration.RANDOMIZATION_NONE) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void setOpen(WifiConfiguration network) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            network.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN);
        } else {
            network.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        }
    }

    private static void setPsk(WifiConfiguration network) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            network.setSecurityParams(WifiConfiguration.SECURITY_TYPE_PSK);
        } else {
            network.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static void log(Context context, int level, String message) {
        RemoteLogger.log(context, level, message);
    }
}
