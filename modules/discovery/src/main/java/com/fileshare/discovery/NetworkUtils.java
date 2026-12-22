package com.fileshare.discovery;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Chooses usable network interfaces/addresses (skip loopback, down and virtual interfaces).
 */
public final class NetworkUtils {
    private NetworkUtils() {}

    private static final List<String> VIRTUAL_NAME_PREFIXES = List.of(
        "docker", "veth", "br-", "virbr", "vmnet", "vboxnet", "tun", "tap", "utun", "wg");

private static final List<String> VIRTUAL_TEXT_HINTS = List.of(
        "docker", "virtualbox", "vmware", "hyper-v", "vethernet", "wireguard",
        "tailscale", "zerotier", "bluetooth", "loopback");

private static final Pattern VIRTUAL_WORDS = Pattern.compile("\\b(tap|tun|wg)\\b");

static boolean looksVirtual(String name, String displayName) {
    String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
    String d = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT);
    for (String p : VIRTUAL_NAME_PREFIXES) {
        if (n.startsWith(p)) return true;
    }
    String text = n + " " + d;
    for (String h : VIRTUAL_TEXT_HINTS) {
        if (text.contains(h)) return true;
    }
    return VIRTUAL_WORDS.matcher(text).find();
}

    /** One address of an interface plus its broadcast address (null if none). */
    record AddrInfo(InetAddress address, InetAddress broadcast) {}

    /** Plain-data snapshot of a NetworkInterface so the filtering is testable. */
    record IfaceInfo(String name, String displayName, boolean up, boolean loopback,
                     boolean pointToPoint, boolean virtual, List<AddrInfo> addresses) {}

    

    // ---------- public API ----------

    /** Local IPv4 addresses of interfaces that are up and not loopback. */
    public static List<InetAddress> localIpv4Addresses() {
        return filterLocalAddresses(readInterfaces());
    }

    /** Broadcast addresses of all usable interfaces (plus 255.255.255.255 as fallback). */
    public static List<InetAddress> broadcastAddresses() {
        return filterBroadcasts(readInterfaces());
    }

    /** True if the address belongs to this machine (used to ignore our own broadcasts). */
public static boolean isLocalAddress(InetAddress address) {
    return isLocalAddress(address, readInterfaces());
}

static boolean isLocalAddress(InetAddress address, List<IfaceInfo> ifaces) {
    if (address == null) return false;
    if (address.isLoopbackAddress()) return true;
    return filterLocalAddresses(ifaces).contains(address);
}

    // ---------- pure filtering (unit tested) ----------

    static List<InetAddress> filterLocalAddresses(List<IfaceInfo> ifaces) {
        Set<InetAddress> result = new LinkedHashSet<>();
        for (IfaceInfo i : ifaces) {
            if (!isUsable(i)) continue;
            for (AddrInfo a : i.addresses()) {
                if (isUsableIpv4(a.address())) result.add(a.address());
            }
        }
        return new ArrayList<>(result);
    }

    static List<InetAddress> filterBroadcasts(List<IfaceInfo> ifaces) {
        Set<InetAddress> result = new LinkedHashSet<>();
        for (IfaceInfo i : ifaces) {
            if (!isUsable(i)) continue;
            for (AddrInfo a : i.addresses()) {
                if (isUsableIpv4(a.address()) && a.broadcast() != null) {
                    result.add(a.broadcast());
                }
            }
        }
        InetAddress fallback = limitedBroadcast();
        if (fallback != null) result.add(fallback);
        return new ArrayList<>(result);
    }

    static boolean isUsable(IfaceInfo i) {
        return i.up() && !i.loopback() && !i.pointToPoint() && !i.virtual()
                && !looksVirtual(i.name(), i.displayName());
    }

    

    static boolean isUsableIpv4(InetAddress a) {
        return a instanceof Inet4Address
                && !a.isLoopbackAddress()
                && !a.isLinkLocalAddress()   // 169.254.x.x
                && !a.isAnyLocalAddress();
    }

    // ---------- thin wrapper over the real system ----------

    static List<IfaceInfo> readInterfaces() {
        List<IfaceInfo> out = new ArrayList<>();
        try {
            var en = NetworkInterface.getNetworkInterfaces();
            if (en == null) return out;
            for (NetworkInterface ni : Collections.list(en)) {
                try {
                    List<AddrInfo> addrs = new ArrayList<>();
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        addrs.add(new AddrInfo(ia.getAddress(), ia.getBroadcast()));
                    }
                    out.add(new IfaceInfo(ni.getName(), ni.getDisplayName(), ni.isUp(),
                            ni.isLoopback(), ni.isPointToPoint(), ni.isVirtual(), addrs));
                } catch (SocketException e) {
                    // skip this one interface, keep going
                }
            }
        } catch (SocketException e) {
            // no network available -> empty list
        }
        return out;
    }

    private static InetAddress limitedBroadcast() {
        try {
            return InetAddress.getByAddress(new byte[] {-1, -1, -1, -1});
        } catch (UnknownHostException e) {
            return null;
        }
    }
}