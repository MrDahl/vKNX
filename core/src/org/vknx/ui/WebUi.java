package org.vknx.ui;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.vknx.device.DeviceRegistry;
import org.vknx.product.Products;
import org.vknx.device.VirtualDevice;
import org.vknx.product.ParamDef;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Local control panel (HTTP on 127.0.0.1 only). The page polls /api/state and /api/log; actions are plain POSTs.
 * No external libraries: the JDK's built-in HTTP server is enough for a classroom-local UI.
 */
public final class WebUi {
	private final HttpServer server;
	private final DeviceRegistry registry;
	private final List<VirtualDevice> devices;
	private final EventLog log;
	private org.vknx.app.Settings settings;
	private boolean supervised;
	private String iface = "";
	private int knxPort = 3671;
	private java.nio.file.Path dataDir = java.nio.file.Path.of(".");
	private final java.util.concurrent.atomic.AtomicBoolean checkShown = new java.util.concurrent.atomic.AtomicBoolean();
	private org.vknx.sim.Subnet net;
	private final long started = System.currentTimeMillis();

	/** Lets the UI report what the KNXnet/IP server can verify (server state, tunnels, last IP frame). */
	public void setNet(final org.vknx.sim.Subnet n) { net = n; }

	/** What the start-up check needs to know: the KNXnet/IP port and the data folder. */
	public void setCheckContext(final int port, final java.nio.file.Path dir) {
		knxPort = port;
		dataDir = dir;
	}

	public WebUi(final int port, final DeviceRegistry registry, final EventLog log) throws IOException {
		this.registry = registry;
		this.devices = registry.devices();
		this.log = log;
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
		server.createContext("/", this::page);
		server.createContext("/web/", this::staticFile);
		server.createContext("/api/state", this::state);
		server.createContext("/api/log", this::logs);
		server.createContext("/api/prog", ex -> action(ex, d -> d.toggleProgrammingMode()));
		server.createContext("/api/act", ex -> {
			final String a = param(ex.getRequestURI(), "a", "");
			final int v = Integer.parseInt(param(ex.getRequestURI(), "v", "0"));
			action(ex, d -> d.behavior().act(a, v));
		});
		server.createContext("/api/press", ex -> action(ex, d -> d.behavior().act("press", 0)));
		server.createContext("/api/products", this::products);
		server.createContext("/api/catalog", this::catalog);
		server.createContext("/api/plan", this::plan);
		server.createContext("/api/settings", this::settingsEndpoint);
		server.createContext("/api/check", this::startupCheck);
		server.createContext("/api/restart", this::restartEndpoint);
		server.createContext("/api/shutdown", ex -> {
			if (!supervised || !"POST".equals(ex.getRequestMethod())) {
				send(ex, 409, "text/plain", utf8("only for the launcher"));
				return;
			}
			send(ex, 200, "text/plain", utf8("ok"));
			new Thread(() -> System.exit(0)).start(); // shutdown hook saves the devices
		});
		server.createContext("/api/update/check", this::updateCheck);
		server.createContext("/api/update/install", this::updateInstall);
		server.createContext("/api/update/status", this::updateStatus);
		server.createContext("/api/layout", this::layout);
		server.createContext("/api/logic", this::logic);
		server.createContext("/api/data", this::dataEndpoint);
		server.createContext("/api/icons", this::icons);
		server.createContext("/api/export", this::exportEndpoint);
		server.createContext("/api/import", this::importEndpoint);
		server.createContext("/api/add", this::add);
		server.createContext("/api/location", this::location);
		server.createContext("/api/rename", this::rename);
		// POST /api/restore: puts back the device that was removed last (undo)
		server.createContext("/api/restore", ex -> {
			if (!"POST".equals(ex.getRequestMethod())) {
				send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
				return;
			}
			try {
				final var d = registry.restoreRemoved();
				send(ex, 200, "text/plain", d.name().getBytes(StandardCharsets.UTF_8));
			}
			catch (final IllegalStateException | IllegalArgumentException e) {
				send(ex, 409, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
			}
			catch (final Exception e) {
				send(ex, 500, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
			}
		});
		server.createContext("/api/remove", ex -> {
			final String n = param(ex.getRequestURI(), "dev", "");
			if (!"POST".equals(ex.getRequestMethod())) {
				send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
				return;
			}
			if (devices.stream().noneMatch(d -> d.name().equals(n))) {
				send(ex, 404, "text/plain", ("there is no device called " + n).getBytes(StandardCharsets.UTF_8));
				return;
			}
			try {
				registry.remove(n);
				send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
			}
			catch (final Exception e) {
				send(ex, 500, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
			}
		});
	}

	private static final java.util.Map<String, String> PLAN_TYPES = java.util.Map.of("png", "image/png", "jpg", "image/jpeg",
			"jpeg", "image/jpeg", "svg", "image/svg+xml", "webp", "image/webp", "gif", "image/gif");
	private static final int PLAN_MAX = 12 * 1024 * 1024;

	private boolean hasPlan() {
		try {
			return planFile(0) != null;
		}
		catch (final IOException e) {
			return false;
		}
	}

	/** The floors that have a plan image, as a JSON array of floor numbers. */
	private String planFloors() {
		final var floors = new java.util.TreeSet<Integer>();
		try (var s = java.nio.file.Files.list(registry.dir())) {
			s.forEach(f -> {
				final int fl = org.vknx.app.DataFiles.planFloor(f.getFileName().toString());
				if (fl >= 0)
					floors.add(fl);
			});
		}
		catch (final IOException e) {}
		return floors.toString().replace(" ", "");
	}

	private java.nio.file.Path planFile(final int floor) throws IOException {
		try (var s = java.nio.file.Files.list(registry.dir())) {
			return s.filter(f -> org.vknx.app.DataFiles.planFloor(f.getFileName().toString()) == floor).findFirst().orElse(null);
		}
	}

	private static int floorOf(final HttpExchange ex) {
		try {
			final int f = Integer.parseInt(param(ex.getRequestURI(), "floor", "0"));
			return f >= 0 && f < org.vknx.app.DataFiles.MAX_FLOORS ? f : -1;
		}
		catch (final NumberFormatException e) {
			return -1;
		}
	}

	/** Floor plan image of a floor (?floor=0..7, default 0): GET returns it, POST ?ext=png stores it (replacing the old one), POST ?remove=1 deletes it. */
	private void plan(final HttpExchange ex) throws IOException {
		try {
			final int floor = floorOf(ex);
			if (floor < 0) {
				send(ex, 400, "text/plain", "no such floor".getBytes(StandardCharsets.UTF_8));
				return;
			}
			if ("GET".equals(ex.getRequestMethod())) {
				final var f = planFile(floor);
				if (f == null) {
					send(ex, 404, "text/plain", "no plan".getBytes(StandardCharsets.UTF_8));
					return;
				}
				final String fn = f.getFileName().toString();
				final String ext = fn.substring(fn.lastIndexOf('.') + 1);
				send(ex, 200, PLAN_TYPES.get(ext), java.nio.file.Files.readAllBytes(f));
				return;
			}
			if (!"POST".equals(ex.getRequestMethod())) {
				send(ex, 405, "text/plain", "GET or POST".getBytes(StandardCharsets.UTF_8));
				return;
			}
			final var old = planFile(floor);
			if ("1".equals(param(ex.getRequestURI(), "remove", ""))) {
				if (old != null)
					java.nio.file.Files.delete(old);
				send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
				return;
			}
			final String ext = param(ex.getRequestURI(), "ext", "").toLowerCase();
			if (!PLAN_TYPES.containsKey(ext)) {
				send(ex, 400, "text/plain", "unsupported image type".getBytes(StandardCharsets.UTF_8));
				return;
			}
			final byte[] body = ex.getRequestBody().readNBytes(PLAN_MAX + 1);
			if (body.length > PLAN_MAX || body.length == 0) {
				send(ex, 400, "text/plain", "image missing or larger than 12 MB".getBytes(StandardCharsets.UTF_8));
				return;
			}
			if (old != null)
				java.nio.file.Files.delete(old);
			java.nio.file.Files.write(registry.dir().resolve(org.vknx.app.DataFiles.planName(floor, ext)), body);
			send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
		}
		catch (final IOException e) {
			send(ex, 500, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
		}
	}

	/**
	 * GET /api/data: what vKNX keeps in its data directory (logs, state backups, floor plan, device state) with sizes.
	 * POST /api/data/clear?what=logs|backups|plan|installation: removes that part. "installation" resets every device to
	 * factory state (with devices=1 it removes them, with plan=1 it also removes the floor plan); it also clears logs and backups.
	 */
	private void dataEndpoint(final HttpExchange ex) throws IOException {
		final var dir = registry.dir();
		try {
			final String path = ex.getRequestURI().getPath();
			if (path.equals("/api/data") && "GET".equals(ex.getRequestMethod())) {
				final var sb = new StringBuilder("{\"items\":[");
				boolean first = true;
				for (final var i : org.vknx.app.DataFiles.inspect(dir)) {
					sb.append(first ? "" : ",").append("{\"id\":").append(q(i.id())).append(",\"files\":").append(i.files())
							.append(",\"bytes\":").append(i.bytes()).append('}');
					first = false;
				}
				send(ex, 200, "application/json; charset=utf-8", utf8(sb.append("]}").toString()));
				return;
			}
			if (!path.equals("/api/data/clear") || !"POST".equals(ex.getRequestMethod())) {
				send(ex, 405, "text/plain", utf8("POST /api/data/clear?what=..."));
				return;
			}
			final String what = param(ex.getRequestURI(), "what", "");
			long freed = 0;
			switch (what) {
				case "logs" -> { freed = org.vknx.app.DataFiles.clearLogs(dir); log.clear(); }
				case "backups" -> freed = org.vknx.app.DataFiles.deleteBackups(dir, 0);
				case "plan" -> freed = org.vknx.app.DataFiles.clearPlan(dir);
				case "installation" -> {
					if ("1".equals(param(ex.getRequestURI(), "devices", ""))) // an empty installation: take the devices away too
						for (final var d : new java.util.ArrayList<>(devices))
							registry.remove(d.name());
					registry.resetAll();
					freed += org.vknx.app.DataFiles.deleteBackups(dir, 0);
					if ("1".equals(param(ex.getRequestURI(), "plan", "")))
						freed += org.vknx.app.DataFiles.clearPlan(dir);
					freed += org.vknx.app.DataFiles.clearLogs(dir);
					log.clear();
				}
				default -> {
					send(ex, 400, "text/plain", utf8("unknown part: " + what));
					return;
				}
			}
			send(ex, 200, "application/json; charset=utf-8", utf8("{\"freed\":" + freed + "}"));
		}
		catch (final Exception e) {
			send(ex, 500, "text/plain", utf8(String.valueOf(e.getMessage())));
		}
	}

	/** GET /api/export: the installation as one {@code .vknx} file (devices with state, floor plan, layout, icons). */
	private void exportEndpoint(final HttpExchange ex) throws IOException {
		try {
			final byte[] zip = org.vknx.device.InstallationFile.export(registry, org.vknx.app.Version.current());
			final String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
			ex.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"vKNX-installation-" + stamp + org.vknx.device.InstallationFile.EXTENSION + "\"");
			log.add("installation", "-", "exported " + devices.size() + " device(s)");
			send(ex, 200, "application/zip", zip);
		}
		catch (final Exception e) {
			send(ex, 500, "text/plain", utf8("Could not export the installation: " + e.getMessage()));
		}
	}

	/**
	 * POST /api/import?dry=1 (body: the file): checks the file and answers what it contains, changing nothing.
	 * POST /api/import: replaces the installation by the file. The current installation is first saved as
	 * backup-before-import.vknx in the data folder.
	 */
	private void importEndpoint(final HttpExchange ex) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", utf8("POST the .vknx file"));
			return;
		}
		// replaces everything: only our own page may ask for it (a custom header cannot be sent by another web site
		// without a CORS preflight, which this server never allows)
		if (ex.getRequestHeaders().getFirst("X-Vknx") == null) {
			send(ex, 403, "text/plain", utf8("not from the vKNX page"));
			return;
		}
		try {
			final byte[] body = ex.getRequestBody().readNBytes((int) org.vknx.device.InstallationFile.MAX_COMPRESSED + 1);
			final org.vknx.device.InstallationFile.Content c;
			try {
				c = org.vknx.device.InstallationFile.read(body);
			}
			catch (final IllegalArgumentException e) {
				send(ex, 400, "text/plain", utf8(e.getMessage()));
				return;
			}
			String backup = "";
			if (!"1".equals(param(ex.getRequestURI(), "dry", ""))) {
				final var f = registry.dir().resolve("backup-before-import" + org.vknx.device.InstallationFile.EXTENSION);
				java.nio.file.Files.write(f, org.vknx.device.InstallationFile.export(registry, org.vknx.app.Version.current()));
				backup = f.toAbsolutePath().toString();
				registry.importInstallation(c);
			}
			final var sm = c.summary();
			final var sb = new StringBuilder("{\"vknx\":").append(q(sm.vknx())).append(",\"created\":").append(q(sm.created()))
					.append(",\"plan\":").append(sm.plan()).append(",\"layout\":").append(sm.layout()).append(",\"icons\":").append(sm.icons())
					.append(",\"backup\":").append(q(backup)).append(",\"devices\":[");
			boolean first = true;
			for (final var d : sm.devices()) {
				sb.append(first ? "" : ",").append("{\"product\":").append(q(d.product())).append(",\"productName\":").append(q(d.productName()))
						.append(",\"name\":").append(q(d.name())).append(",\"line\":").append(d.line() == null ? "null" : q(d.line()))
						.append(",\"secure\":").append(d.secure()).append(",\"state\":").append(d.hasState()).append('}');
				first = false;
			}
			sb.append("],\"skipped\":[");
			first = true;
			for (final var n : sm.skipped()) {
				sb.append(first ? "" : ",").append(q(n));
				first = false;
			}
			send(ex, 200, "application/json; charset=utf-8", utf8(sb.append("]}").toString()));
		}
		catch (final Exception e) {
			send(ex, 500, "text/plain", utf8("Could not import the installation: " + e.getMessage()));
		}
	}

	/** The icons the user chose for devices and channels, stored as opaque JSON text in icons.json. */
	private void icons(final HttpExchange ex) throws IOException {
		final var f = registry.dir().resolve("icons.json");
		if ("POST".equals(ex.getRequestMethod())) {
			final byte[] body = ex.getRequestBody().readNBytes(2_000_001);
			if (body.length > 2_000_000) {
				send(ex, 400, "text/plain", utf8("too large"));
				return;
			}
			java.nio.file.Files.write(f, body);
			send(ex, 200, "text/plain", utf8("ok"));
		}
		else
			send(ex, 200, "application/json; charset=utf-8",
					java.nio.file.Files.exists(f) ? java.nio.file.Files.readAllBytes(f) : utf8("{\"icons\":{}}"));
	}

	/** Placement of inputs/outputs on the floor plan, stored as opaque JSON text in plan-layout.json. */
	/**
	 * The circuit of a logic module. GET returns the circuit text and the live value of every element
	 * ({@code live=1}: values only); POST stores a new circuit (400 with the reason if it is not accepted).
	 */
	private void logic(final HttpExchange ex) throws IOException {
		final String name = param(ex.getRequestURI(), "dev", "");
		final var dev = devices.stream().filter(d -> d.name().equals(name)).findFirst();
		if (dev.isEmpty() || !(dev.get().behavior() instanceof final org.vknx.device.LogicBehavior lb)) {
			send(ex, 404, "text/plain", utf8("no such logic module"));
			return;
		}
		if ("POST".equals(ex.getRequestMethod())) {
			final byte[] body = ex.getRequestBody().readNBytes(100_001);
			if (body.length > 100_000) {
				send(ex, 400, "text/plain", utf8("too large"));
				return;
			}
			final String err = lb.setCircuit(new String(body, StandardCharsets.UTF_8));
			if (err == null)
				send(ex, 200, "text/plain", utf8("ok"));
			else
				send(ex, 400, "text/plain", utf8(err));
			return;
		}
		final boolean liveOnly = "1".equals(param(ex.getRequestURI(), "live", "0"));
		final var sb = new StringBuilder("{");
		if (!liveOnly)
			sb.append("\"circuit\":").append(q(lb.circuit())).append(',');
		sb.append("\"live\":{").append(lb.live().entrySet().stream().map(e -> q(e.getKey()) + ":" + (e.getValue() ? 1 : 0))
				.collect(Collectors.joining(","))).append("}}");
		send(ex, 200, "application/json; charset=utf-8", utf8(sb.toString()));
	}

	private void layout(final HttpExchange ex) throws IOException {
		final var f = registry.dir().resolve("plan-layout.json");
		if ("POST".equals(ex.getRequestMethod())) {
			final byte[] body = ex.getRequestBody().readNBytes(1_000_001);
			if (body.length > 1_000_000) {
				send(ex, 400, "text/plain", "too large".getBytes(StandardCharsets.UTF_8));
				return;
			}
			java.nio.file.Files.write(f, body);
			send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
		}
		else
			send(ex, 200, "application/json; charset=utf-8",
					java.nio.file.Files.exists(f) ? java.nio.file.Files.readAllBytes(f) : "{\"items\":[]}".getBytes(StandardCharsets.UTF_8));
	}

	/** Settings of this instance, whether a launcher supervises the process (restart/update possible) and the shown interface address. */
	public void configure(final org.vknx.app.Settings settings, final boolean supervised, final String iface) {
		this.settings = settings;
		this.supervised = supervised;
		this.iface = iface;
	}

	private static byte[] utf8(final String s) { return s.getBytes(StandardCharsets.UTF_8); }

	private void settingsEndpoint(final HttpExchange ex) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", utf8("POST only"));
			return;
		}
		try {
			final String routing = param(ex.getRequestURI(), "routing", "");
			final String discovery = param(ex.getRequestURI(), "discovery", "");
			final String startupCheck = param(ex.getRequestURI(), "startupCheck", "");
			if (!startupCheck.isEmpty())
				settings.setStartupCheckEvery(Boolean.parseBoolean(startupCheck));
			else if (!discovery.isEmpty())
				settings.setAutoDiscovery(Boolean.parseBoolean(discovery));
			else if (!routing.isEmpty())
				settings.setLineRouting(Boolean.parseBoolean(routing));
			else
				settings.setLine(param(ex.getRequestURI(), "line", ""));
			send(ex, 200, "text/plain", utf8("ok"));
		}
		catch (final Exception e) {
			send(ex, 400, "text/plain", utf8(String.valueOf(e.getMessage())));
		}
	}

	/** Runs the start-up check. With auto=1 (the check the page starts by itself) it counts as shown, so it is not started again. */
	private void startupCheck(final HttpExchange ex) throws IOException {
		if ("1".equals(param(ex.getRequestURI(), "auto", "")) && checkShown.compareAndSet(false, true) && settings != null)
			try {
				settings.markStartupCheckDone();
			}
			catch (final IOException ignore) {}
		send(ex, 200, "application/json; charset=utf-8", utf8(org.vknx.app.StartupCheck.json(org.vknx.app.StartupCheck.run(dataDir, knxPort))));
	}

	private void restartEndpoint(final HttpExchange ex) throws IOException {
		if (!supervised) {
			send(ex, 409, "text/plain", utf8("not started by the vKNX launcher: close and start the program again"));
			return;
		}
		send(ex, 200, "text/plain", utf8("ok"));
		new Thread(() -> {
			try {
				Thread.sleep(300);
			}
			catch (final InterruptedException ignore) {}
			System.exit(75); // exit code 75 = "restart me" for the launcher
		}).start();
	}

	private void updateCheck(final HttpExchange ex) throws IOException {
		try {
			final var i = org.vknx.app.Updater.check();
			send(ex, 200, "application/json; charset=utf-8", utf8("{\"current\":" + q(i.current()) + ",\"latest\":" + q(i.latest())
					+ ",\"newer\":" + i.newer() + ",\"notes\":" + q(i.notes()) + ",\"page\":" + q(i.page()) + ",\"asset\":" + q(i.asset())
					+ ",\"canInstall\":" + (supervised && !i.asset().isEmpty()) + "}"));
		}
		catch (final Throwable e) { // also Errors: an uncaught one would drop the connection and show "Failed to fetch"
			send(ex, 502, "text/plain", utf8(String.valueOf(e.getMessage() != null ? e.getMessage() : e)));
		}
	}

	private void updateInstall(final HttpExchange ex) throws IOException {
		if (!supervised || !"POST".equals(ex.getRequestMethod())) {
			send(ex, 409, "text/plain", utf8("updates can only be installed from the installed vKNX program"));
			return;
		}
		try {
			org.vknx.app.Updater.downloadAndInstall(param(ex.getRequestURI(), "asset", ""), () -> System.exit(77));
			send(ex, 200, "text/plain", utf8("ok"));
		}
		catch (final Exception e) {
			send(ex, 400, "text/plain", utf8(String.valueOf(e.getMessage())));
		}
	}

	private void updateStatus(final HttpExchange ex) throws IOException {
		send(ex, 200, "application/json; charset=utf-8", utf8("{\"state\":" + q(org.vknx.app.Updater.state) + ",\"bytes\":"
				+ org.vknx.app.Updater.bytes + ",\"total\":" + org.vknx.app.Updater.total + ",\"error\":" + q(org.vknx.app.Updater.error) + "}"));
	}

	private void products(final HttpExchange ex) throws IOException {
		final String json = Products.ALL.values().stream().map(p -> "{\"key\":" + q(p.key()) + ",\"name\":" + q(p.name()) + "}").collect(Collectors.joining(",", "[", "]"));
		send(ex, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
	}

	private void add(final HttpExchange ex) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
			return;
		}
		try {
			final String line = param(ex.getRequestURI(), "line", "");
			final var where = line.isEmpty() ? null : org.vknx.device.DeviceRegistry.parseLine(line);
			if (!line.isEmpty() && where == null)
				throw new IllegalArgumentException("line must look like 1.1 (area 0-15, line 0-15)");
			registry.add(param(ex.getRequestURI(), "product", ""), param(ex.getRequestURI(), "name", ""), where);
			send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
		}
		catch (final Exception e) {
			send(ex, 400, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
		}
	}

	/** Wires a device to another line: POST ?dev=Name&line=1.2 (empty line = placed by its address again). */
	private void location(final HttpExchange ex) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
			return;
		}
		try {
			final String text = param(ex.getRequestURI(), "line", "");
			final var where = org.vknx.device.DeviceRegistry.parseLine(text);
			if (where == null && !text.isEmpty())
				throw new IllegalArgumentException("line must look like 1.1 (area 0-15, line 0-15)");
			registry.setLocation(param(ex.getRequestURI(), "dev", ""), where);
			send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
		}
		catch (final Exception e) {
			send(ex, 400, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
		}
	}

	/** Gives a device another name: POST /api/rename?dev=old&to=new. */
	private void rename(final HttpExchange ex) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
			return;
		}
		final String from = param(ex.getRequestURI(), "dev", ""), to = param(ex.getRequestURI(), "to", "");
		if (devices.stream().noneMatch(d -> d.name().equals(from))) {
			send(ex, 404, "text/plain", ("there is no device called " + from).getBytes(StandardCharsets.UTF_8));
			return;
		}
		try {
			registry.rename(from, to);
			send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
		}
		catch (final IllegalArgumentException e) {
			send(ex, 400, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
		}
		catch (final Exception e) {
			send(ex, 500, "text/plain", String.valueOf(e.getMessage()).getBytes(StandardCharsets.UTF_8));
		}
	}

	public void start() { server.start(); }

	public void stop() { server.stop(0); }

	private static final Map<String, String> MIME = Map.of("html", "text/html; charset=utf-8", "css", "text/css; charset=utf-8",
			"js", "text/javascript; charset=utf-8", "svg", "image/svg+xml", "png", "image/png", "json", "application/json; charset=utf-8");

	/** Serves the bundled UI files (css, js, images) from the jar / classpath under /web/. Nothing outside it is reachable. */
	private void staticFile(final HttpExchange ex) throws IOException {
		final String path = ex.getRequestURI().getPath().substring("/web/".length());
		if (!path.matches("[A-Za-z0-9_\\-]+(/[A-Za-z0-9_\\-]+)*\\.[a-z]{2,4}") || !MIME.containsKey(path.substring(path.lastIndexOf('.') + 1))) {
			send(ex, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
			return;
		}
		try (InputStream in = WebUi.class.getResourceAsStream("/web/" + path)) {
			if (in == null) {
				send(ex, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
				return;
			}
			send(ex, 200, MIME.get(path.substring(path.lastIndexOf('.') + 1)), in.readAllBytes());
		}
	}

	private void page(final HttpExchange ex) throws IOException {
		if (!ex.getRequestURI().getPath().equals("/") && !ex.getRequestURI().getPath().equals("/index.html")) {
			send(ex, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
			return;
		}
		try (InputStream in = WebUi.class.getResourceAsStream("/web/index.html")) {
			final byte[] b = in == null ? "missing index.html".getBytes(StandardCharsets.UTF_8) : in.readAllBytes();
			send(ex, 200, "text/html; charset=utf-8", b);
		}
	}

	private void state(final HttpExchange ex) throws IOException {
		final var sb = new StringBuilder("{\"version\":" + q(org.vknx.app.Version.current()) + ",\"line\":" + q(settings == null ? "1.1" : settings.line())
				+ ",\"routing\":" + (settings == null || settings.lineRouting())
				+ ",\"discovery\":" + (settings != null && settings.autoDiscovery())
				+ ",\"checkEvery\":" + (settings != null && settings.startupCheckEvery())
				+ ",\"checkOnStart\":" + (settings != null && settings.startupCheckDue() && !checkShown.get())
				+ ",\"uplink\":" + q(net == null ? "" : net.topology().uplinkLine().toString()) + ",\"iface\":" + q(iface) + ",\"supervised\":" + supervised + ",\"started\":" + started
				+ ",\"plan\":" + hasPlan() + ",\"plans\":" + planFloors() + ",\"now\":" + System.currentTimeMillis() + ",\"link\":" + linkJson() + ",\"devices\":[");
		boolean first = true;
		for (final VirtualDevice d : devices) {
			if (!first)
				sb.append(',');
			first = false;
			sb.append("{\"name\":").append(q(d.name())).append(",\"product\":").append(q(d.product().key()))
					.append(",\"productName\":").append(q(d.product().name())).append(",\"address\":").append(q(d.address().toString()))
					.append(",\"unassigned\":").append(d.address().getRawAddress() == 0xFFFF)
					.append(",\"line\":").append(q(d.placement().toString())).append(",\"location\":").append(q(d.location() == null ? "" : d.location().toString()))
					.append(",\"programming\":").append(d.programmingMode()).append(",\"loaded\":")
					.append(d.applicationLoaded()).append(",\"downloads\":").append(d.downloadCount())
					.append(",\"downloadState\":").append(q(d.downloadState()))
					.append(",\"secure\":").append(d.product().secure())
					.append(",\"serial\":").append(q(d.serialEts())).append(",\"fdsk\":").append(q(d.fdskHex())).append(",\"cert\":").append(q(d.certificate()))
					.append(",\"foreignApp\":").append(q(d.foreignApplication()))
					.append(",\"lastEts\":").append(q(d.lastEtsAction())).append(",\"lastEtsAt\":").append(d.lastEtsAt())
					.append(",\"secMode\":").append(d.securityModeOn()).append(",\"toolKey\":").append(d.toolKeyActive())
					.append(",\"params\":[");
			boolean fp = true;
			for (final ParamDef p : d.product().params()) {
				if (!fp)
					sb.append(',');
				fp = false;
				final int v = d.param(p.name());
				final var choice = p.choices().stream().filter(c -> c.value() == v).findFirst();
				final boolean visible = d.visible(p.when());
				sb.append("{\"text\":").append(q(p.text())).append(",\"group\":").append(q(p.group()))
						.append(",\"visible\":").append(visible)
						.append(",\"value\":").append(q(p.isText() ? d.paramText(p.name()) : choice.map(c -> c.text()).orElse(String.valueOf(v))))
						.append('}');
			}
			sb.append("],\"assoc\":[");
			boolean fa = true;
			for (final int[] a : d.associationView()) {
				if (!fa)
					sb.append(',');
				fa = false;
				final var o = d.product().object(a[1]);
				sb.append("{\"ga\":").append(q(new io.calimero.GroupAddress(a[0]).toString())).append(",\"obj\":").append(a[1])
						.append(",\"text\":").append(q(o.map(x -> x.text()).orElse("?")))
						.append(",\"function\":").append(q(o.map(x -> x.functionText()).orElse("")))
						.append(",\"dpt\":").append(q(o.map(x -> x.dpt() == null ? "" : TelegramDecoder.pretty(x.dpt())).orElse("")))
						.append(",\"size\":").append(o.map(x -> x.sizeBits()).orElse(1))
						.append(",\"flags\":").append(a[2]).append('}');
			}
			sb.append("],\"view\":{");
			sb.append(d.behavior().view().entrySet().stream().map(e -> q(e.getKey()) + ":" + val(e.getValue()))
					.collect(Collectors.joining(",")));
			sb.append("}}");
		}
		sb.append("]}");
		send(ex, 200, "application/json; charset=utf-8", sb.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** Distinct DPTs per group address as declared by the products of the devices that have the address associated. */
	private Map<String, java.util.Set<String>> dptsByGroup() {
		final var m = new java.util.HashMap<String, java.util.Set<String>>();
		for (final VirtualDevice d : devices)
			for (final int[] a : d.associationView()) {
				final var set = m.computeIfAbsent(new io.calimero.GroupAddress(a[0]).toString(), k -> new java.util.TreeSet<>());
				d.product().object(a[1]).map(o -> o.dpt()).filter(x -> x != null && !x.isEmpty()).ifPresent(set::add);
			}
		return m;
	}

	private void logs(final HttpExchange ex) throws IOException {
		final long since = Long.parseLong(param(ex.getRequestURI(), "since", "0"));
		final var entries = log.since(since);
		final var dpts = dptsByGroup();
		final String json = entries.stream().map(e -> {
			final var sb = new StringBuilder("{\"seq\":" + e.seq() + ",\"ts\":" + e.ts() + ",\"t\":" + q(e.time()) + ",\"cat\":"
					+ q(e.category()) + ",\"dev\":" + q(e.device()) + ",\"text\":" + q(e.text()));
			final var tg = e.telegram();
			if (tg != null) {
				final var r = tg.group() ? TelegramDecoder.decode(tg.tpdu(), tg.service(), dpts.getOrDefault(tg.destination(), java.util.Set.of()))
						: new TelegramDecoder.Result(null, null);
				sb.append(",\"tg\":{\"origin\":").append(q(tg.origin())).append(",\"src\":").append(q(tg.source()))
						.append(",\"dst\":").append(q(tg.destination())).append(",\"group\":").append(tg.group())
						.append(",\"svc\":").append(q(tg.service())).append(",\"tpdu\":").append(q(tg.tpdu()))
						.append(",\"prio\":").append(q(tg.priority())).append(",\"hops\":").append(tg.hops())
						.append(",\"dpt\":").append(r.dpt() == null ? "null" : q(r.dpt()))
						.append(",\"value\":").append(r.value() == null ? "null" : q(r.value())).append('}');
			}
			return sb.append('}').toString();
		}).collect(Collectors.joining(",", "{\"entries\":[", "]}"));
		send(ex, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
	}

	/** What can honestly be said about the connection: the API answers (by construction), the server state, tunnels, last IP frame. */
	private String linkJson() {
		if (net == null)
			return "{\"server\":\"none\",\"port\":0,\"tunnels\":[],\"lastIpFrame\":0}";
		final var s = net.linkStatus();
		return "{\"server\":" + q(s.serverState()) + ",\"port\":" + s.port() + ",\"lastIpFrame\":" + s.lastIpFrameMillis()
				+ ",\"tunnels\":" + s.tunnels().stream().map(t -> "{\"address\":" + q(t.address()) + ",\"since\":" + t.sinceMillis()
						+ ",\"type\":" + q(t.type()) + "}").collect(Collectors.joining(",", "[", "]")) + "}";
	}

	/** Product catalogue for the "add device" dialog and the device details (static; fetched once by the UI). */
	private void catalog(final HttpExchange ex) throws IOException {
		final String json = Products.ALL.values().stream().map(p -> {
			final var i = org.vknx.product.ProductInfo.of(p);
			return "{\"key\":" + q(p.key()) + ",\"name\":" + q(p.name()) + ",\"title\":" + q(i.title()) + ",\"category\":" + q(i.category())
					+ ",\"icon\":" + q(i.icon()) + ",\"description\":" + q(i.description()) + ",\"order\":" + q(p.orderNumber())
					+ ",\"objects\":" + p.objects().stream().map(o -> "{\"number\":" + o.number() + ",\"text\":" + q(o.text()) + ",\"function\":"
							+ q(o.functionText()) + ",\"size\":" + q(o.etsObjectSize()) + ",\"dpt\":" + q(o.dpt() == null || o.dpt().isEmpty() ? "" : TelegramDecoder.pretty(o.dpt()))
							+ ",\"flags\":" + q((o.read() ? "R" : "") + (o.write() ? "W" : "") + (o.transmit() ? "T" : "") + (o.update() ? "U" : "")) + "}")
					.collect(Collectors.joining(",", "[", "]")) + "}";
		}).collect(Collectors.joining(",", "[", "]"));
		send(ex, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
	}

	private void action(final HttpExchange ex, final java.util.function.Consumer<VirtualDevice> a) throws IOException {
		if (!"POST".equals(ex.getRequestMethod())) {
			send(ex, 405, "text/plain", "POST only".getBytes(StandardCharsets.UTF_8));
			return;
		}
		final String name = param(ex.getRequestURI(), "dev", "");
		final var dev = devices.stream().filter(d -> d.name().equals(name)).findFirst();
		if (dev.isEmpty()) {
			send(ex, 404, "text/plain", "no such device".getBytes(StandardCharsets.UTF_8));
			return;
		}
		a.accept(dev.get());
		send(ex, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
	}

	private static String param(final URI uri, final String key, final String def) {
		final String q = uri.getRawQuery();
		if (q == null)
			return def;
		for (final String kv : q.split("&")) {
			final String[] p = kv.split("=", 2);
			if (p[0].equals(key) && p.length == 2)
				return java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8);
		}
		return def;
	}

	private static void send(final HttpExchange ex, final int code, final String type, final byte[] body) throws IOException {
		ex.getResponseHeaders().set("Content-Type", type);
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		ex.sendResponseHeaders(code, body.length);
		try (var os = ex.getResponseBody()) {
			os.write(body);
		}
	}

	private static String val(final Object o) {
		if (o instanceof final java.util.List<?> l)
			return l.stream().map(WebUi::val).collect(java.util.stream.Collectors.joining(",", "[", "]"));
		return o instanceof Boolean || o instanceof Number ? String.valueOf(o) : q(String.valueOf(o));
	}

	static String q(final String s) {
		final var sb = new StringBuilder("\"");
		for (final char c : s.toCharArray()) {
			switch (c) {
				case '"' -> sb.append("\\\"");
				case '\\' -> sb.append("\\\\");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				default -> {
					if (c < 0x20)
						sb.append(String.format("\\u%04x", (int) c));
					else
						sb.append(c);
				}
			}
		}
		return sb.append('"').toString();
	}

}
