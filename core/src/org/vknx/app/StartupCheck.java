package org.vknx.app;

import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The start-up check: does everything ETS needs seem to be in place on this computer? The main test does what ETS does
 * (a KNXnet/IP search on every network adapter) and sees whether vKNX answers.
 */
public final class StartupCheck {
	/** status is "ok", "warn" or "fail". */
	public record Item(String status, String title, String detail) {}

	private static final String DISCOVERY = "224.0.23.12";
	private static final int DISCOVERY_PORT = 3671;

	private StartupCheck() {}

	public static List<Item> run(final Path dir, final int knxPort) {
		final var items = new ArrayList<Item>();
		items.add(new Item("ok", "The vKNX engine is running", "vKNX " + Version.current() + ", Java " + Runtime.version().feature()));
		items.add(dataFolder(dir));
		final var found = addresses();
		if (found.usable.isEmpty()) {
			items.add(new Item("fail", "No network connection found",
					found.selfAssigned.isEmpty()
							? "ETS finds vKNX through the network, also when ETS runs on this same computer. Connect to Wi-Fi or a network cable and run the check again."
							: "Only a self-assigned address (" + String.join(", ", found.selfAssigned)
									+ ") was found, so the computer is not really connected. Check the Wi-Fi or the cable and run the check again."));
			return items;
		}
		items.add(new Item("ok", "Network connection found", String.join(", ", found.usable.stream().map(a -> a.getHostAddress()).toList())));
		items.add(search(found.nifs, knxPort));
		return items;
	}

	private static Item dataFolder(final Path dir) {
		try {
			final Path t = Files.createTempFile(dir, "check", ".tmp");
			Files.delete(t);
			final long free = Files.getFileStore(dir).getUsableSpace() >> 20;
			if (free < 300)
				return new Item("warn", "Little free disk space", "Only " + free + " MB free where vKNX keeps its data (" + dir + "). Free some space.");
			return new Item("ok", "vKNX can save its data", dir + " (" + (free >= 2048 ? (free >> 10) + " GB" : free + " MB") + " free)");
		}
		catch (final Exception e) {
			return new Item("fail", "vKNX cannot save its data", dir + ": " + e.getMessage());
		}
	}

	private record Found(List<InetAddress> usable, List<String> selfAssigned, List<NetworkInterface> nifs) {}

	private static Found addresses() {
		final var usable = new ArrayList<InetAddress>();
		final var self = new ArrayList<String>();
		final var nifs = new ArrayList<NetworkInterface>();
		try {
			for (final var nif : java.util.Collections.list(NetworkInterface.getNetworkInterfaces())) {
				if (!nif.isUp() || nif.isLoopback() || !nif.supportsMulticast())
					continue;
				boolean any = false;
				for (final var a : java.util.Collections.list(nif.getInetAddresses())) {
					if (!(a instanceof Inet4Address))
						continue;
					if (a.isLinkLocalAddress())
						self.add(a.getHostAddress());
					else {
						usable.add(a);
						any = true;
					}
				}
				if (any)
					nifs.add(nif);
			}
		}
		catch (final Exception ignore) {}
		return new Found(usable, self, nifs);
	}

	/** Sends a KNXnet/IP search on every adapter at once and waits for vKNX's answer, as ETS would. */
	private static Item search(final List<NetworkInterface> nifs, final int knxPort) {
		final var answered = new ConcurrentHashMap<String, Integer>();
		final var threads = new ArrayList<Thread>();
		for (final var nif : nifs)
			threads.add(Thread.startVirtualThread(() -> {
				for (final var a : java.util.Collections.list(nif.getInetAddresses())) {
					if (!(a instanceof Inet4Address) || a.isLinkLocalAddress())
						continue;
					try (var s = new MulticastSocket(new InetSocketAddress(a, 0))) {
						s.setNetworkInterface(nif);
						s.setSoTimeout(300);
						// KNXnet/IP SEARCH_REQUEST; the reply address in it is this socket, as ETS does
						final byte[] ip = a.getAddress();
						final int lp = s.getLocalPort();
						final byte[] req = { 6, 0x10, 2, 1, 0, 14, 8, 1, ip[0], ip[1], ip[2], ip[3], (byte) (lp >> 8), (byte) lp };
						s.send(new DatagramPacket(req, req.length, InetAddress.getByName(DISCOVERY), DISCOVERY_PORT));
						final long end = System.currentTimeMillis() + 2000;
						while (System.currentTimeMillis() < end) {
							final var in = new DatagramPacket(new byte[512], 512);
							try {
								s.receive(in);
							}
							catch (final java.net.SocketTimeoutException t) {
								continue;
							}
							final byte[] d = in.getData();
							if (in.getLength() >= 14 && d[2] == 2 && d[3] == 2) { // SEARCH_RESPONSE
								answered.put(a.getHostAddress(), ((d[12] & 0xff) << 8) | (d[13] & 0xff));
								return;
							}
						}
					}
					catch (final Exception ignore) {}
				}
			}));
		for (final var t : threads)
			try {
				t.join(4000);
			}
			catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		if (answered.isEmpty())
			return new Item("fail", "ETS may not find vKNX",
					"A test search on this computer got no answer from vKNX. Another program may be using the KNXnet/IP port (3671), or a firewall blocks it. "
							+ "In Windows Firewall, allow vKNX on private networks, then run the check again.");
		if (answered.values().stream().noneMatch(p -> p == knxPort))
			return new Item("warn", "Something else answered the search",
					"A KNXnet/IP device other than this vKNX answered (port " + answered.values().iterator().next() + "). ETS may list it as well.");
		return new Item("ok", "ETS can find vKNX", "vKNX answered a search on " + String.join(", ", answered.keySet().stream().sorted().toList()) + " (port " + knxPort + ")");
	}

	public static String json(final List<Item> items) {
		final var sb = new StringBuilder("{\"items\":[");
		boolean first = true;
		for (final var i : items) {
			if (!first)
				sb.append(',');
			first = false;
			sb.append("{\"status\":").append(q(i.status())).append(",\"title\":").append(q(i.title())).append(",\"detail\":").append(q(i.detail())).append('}');
		}
		return sb.append("]}").toString();
	}

	private static String q(final String s) {
		final var sb = new StringBuilder("\"");
		for (final char c : s.toCharArray())
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				default -> sb.append(c < 0x20 ? " " : String.valueOf(c));
			}
		return sb.append('"').toString();
	}
}
