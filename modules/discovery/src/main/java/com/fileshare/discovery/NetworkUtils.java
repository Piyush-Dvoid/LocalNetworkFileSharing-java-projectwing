package com.fileshare.discovery;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Selects usable IPv4 network interfaces and their broadcast addresses.
 */
public final class NetworkUtils {

    private NetworkUtils() {
    }

    /** Local IPv4 addresses of interfaces that are up and not loopback or virtual. */
    public static List<InetAddress> localIpv4Addresses() {
        Set<InetAddress> addresses = new LinkedHashSet<>();

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return List.of();
            }

            while (interfaces.hasMoreElements()) {
                NetworkInterface networkInterface = interfaces.nextElement();

                if (!isUsable(networkInterface)) {
                    continue;
                }

                Enumeration<InetAddress> interfaceAddresses =
                        networkInterface.getInetAddresses();

                while (interfaceAddresses.hasMoreElements()) {
                    InetAddress address = interfaceAddresses.nextElement();
                    if (address instanceof Inet4Address) {
                        addresses.add(address);
                    }
                }
            }
        } catch (SocketException exception) {
            return List.copyOf(addresses);
        }

        return List.copyOf(addresses);
    }

    /** Broadcast addresses of usable interfaces, plus the limited broadcast fallback. */
    public static List<InetAddress> broadcastAddresses() {
        Set<InetAddress> addresses = new LinkedHashSet<>();

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface networkInterface = interfaces.nextElement();

                    if (!isUsable(networkInterface)) {
                        continue;
                    }

                    for (InterfaceAddress interfaceAddress :
                            networkInterface.getInterfaceAddresses()) {
                        InetAddress broadcast = interfaceAddress.getBroadcast();
                        if (broadcast instanceof Inet4Address) {
                            addresses.add(broadcast);
                        }
                    }
                }
            }
        } catch (SocketException ignored) {
            // Keep any addresses already discovered and add the fallback below.
        }

        try {
            addresses.add(InetAddress.getByName("255.255.255.255"));
        } catch (UnknownHostException exception) {
            throw new IllegalStateException("Unable to resolve IPv4 broadcast address", exception);
        }

        return List.copyOf(addresses);
    }

    private static boolean isUsable(NetworkInterface networkInterface)
            throws SocketException {
        return networkInterface.isUp()
                && !networkInterface.isLoopback()
                && !networkInterface.isVirtual();
    }
}
