package com.dac.threatdetector.app;

import com.dac.threatdetector.app.bridge.Bridge;
import com.dac.threatdetector.app.bridge.FxBridgeHost;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import javax.imageio.ImageIO;
import netscape.javascript.JSObject;

/**
 * JavaFX shell: hosts the unchanged front-end in a WebView and wires the
 * bridge. Modes: normal, --smoke-test (bridge + dataset + JSON report),
 * --compat-audit (WebKit feature report), --perf and --screenshot.
 * Window policy lives in WindowState: 90% of the visual bounds capped at
 * 1280x800, saved geometry only when it still fits a screen, and
 * --reset-window support.
 */
public final class App extends Application {

    private static final Logger LOG = Logger.getLogger(App.class.getName());
    private static final String DARK = "#101418";

    /** Process start, for time-to-page-ready numbers in perf output. */
    public static final long START_NANOS = System.nanoTime();

    private final ObjectMapper mapper = new ObjectMapper();
    private WebHost host;
    private Bridge bridge;
    private FxBridgeHost bridgeHost;
    private Stage stage;
    private WebView webView;
    private WebEngine engine;
    /* WebKit paints a blank white canvas while a new document loads, which
       flashes on tab switches. The last painted page is held over the view
       until the incoming page has painted, then cross-fades into it. */
    private ImageView navCurtain;
    private WritableImage lastPage;
    private FadeTransition navFade;
    private boolean pageEverReady;
    private int navCurtainGeneration;
    private boolean smoke;
    private boolean compat;
    private boolean screenshot;
    private boolean perf;
    private boolean perfReduced;
    private boolean resetWindow;
    private String pageName = "index.html";
    private String screenshotOut = "";
    private String clickSelector = "";
    private String scrollSelector = "";
    private Object smokeCallback;
    private boolean perfStarted;
    private boolean perfReported;
    private boolean navFailing;
    private String perfPhase = "none";
    private String perfInitialUrl;
    private long hostReadyMs;
    private long engineReadyMs;
    private long pageReadyMs;

    /* ---- window state ---- */
    private Path windowStateFile;
    private WindowState.Bounds chosenBounds;
    private String boundsSource = "default (none)";
    private WindowState.Bounds savedCandidate;
    private Map<String, Object> windowReport;

    /* ---- smoke theme phases: set dark -> reload -> check -> set light ->
       reload -> check -> restore -> batch ---- */
    private String smokePhase = "set-dark";
    private String originalTheme;
    private final Map<String, Object> themeResults = new LinkedHashMap<>();

    @Override
    public void start(Stage primaryStage) {
        this.stage = primaryStage;
        List<String> args = getParameters().getRaw();
        smoke = args.contains("--smoke-test");
        compat = args.contains("--compat-audit");
        screenshot = args.contains("--screenshot");
        perf = args.contains("--perf");
        perfReduced = args.contains("--perf-reduced");
        resetWindow = args.contains("--reset-window");
        pageName = value(args, "--page=", "index.html");
        screenshotOut = value(args, "--screenshot-out=", "");
        clickSelector = value(args, "--click=", "");
        scrollSelector = value(args, "--scroll=", "");

        try {
            host = WebHost.start();
            hostReadyMs = (System.nanoTime() - START_NANOS) / 1_000_000;
            webView = new WebView();
            engine = webView.getEngine();
            engine.setJavaScriptEnabled(true);
            engine.setUserAgent(engine.getUserAgent() + " ThreatDetectorJavaFX "
                    + WindowsTheme.userAgentMarker());

            Path userData = Path.of(System.getenv("APPDATA"), "ThreatDetector", "webdata");
            Files.createDirectories(userData);
            engine.setUserDataDirectory(userData.toFile());
            engineReadyMs = (System.nanoTime() - START_NANOS) / 1_000_000;

            bridgeHost = new FxBridgeHost(primaryStage);
            bridge = new Bridge(bridgeHost);
            bridgeHost.setNavPrepare(this::captureNavSnapshot);

            StackPane root = new StackPane(webView);
            navCurtain = new ImageView();
            navCurtain.setManaged(false);
            navCurtain.setMouseTransparent(true);
            navCurtain.setPreserveRatio(false);
            navCurtain.setVisible(false);
            navCurtain.fitWidthProperty().bind(root.widthProperty());
            navCurtain.fitHeightProperty().bind(root.heightProperty());
            root.getChildren().add(navCurtain);
            Scene scene = new Scene(root, 1, 1, Color.web(DARK));
            scene.setOnKeyPressed(event -> {
                if (event.getCode() == KeyCode.F11) {
                    stage.setFullScreen(!stage.isFullScreen());
                } else if (event.getCode() == KeyCode.ESCAPE && stage.isFullScreen()) {
                    stage.setFullScreen(false);
                }
            });

            applyWindowGeometry(primaryStage, scene);

            engine.locationProperty().addListener((obs, oldUrl, newUrl) -> {
                LOG.info("NAV " + oldUrl + " -> " + newUrl);
                if (perf && perfStarted && !perfReported && perfInitialUrl != null
                        && newUrl != null && !newUrl.equals(perfInitialUrl)) {
                    failPerfNavigation(newUrl);
                }
            });
            engine.getLoadWorker().stateProperty().addListener((obs, oldState, newState) -> {
                if (newState == Worker.State.SCHEDULED) {
                    bridge.setPageReady(false);
                    showNavCurtain();
                } else if (newState == Worker.State.SUCCEEDED) {
                    onPageReady();
                    hideNavCurtain();
                } else if (newState == Worker.State.FAILED) {
                    Throwable error = engine.getLoadWorker().getException();
                    LOG.log(Level.SEVERE, "Page load failed", error);
                    hideNavCurtain();
                    if (harnessMode()) {
                        failRun(error == null ? "page load failed" : error.toString());
                    }
                }
            });

            // Show the decorated window before the page loads so the title bar
            // and buttons appear immediately instead of after page-ready.
            primaryStage.show();
            captureWindowReport();

            engine.load(host.baseUrl() + pageName);
        } catch (Throwable error) {
            LOG.log(Level.SEVERE, "Startup failed", error);
            if (harnessMode()) {
                failRun(error.toString());
            } else {
                Platform.exit();
            }
        }
    }

    private static String value(List<String> args, String prefix, String fallback) {
        for (String arg : args) {
            if (arg.startsWith(prefix)) {
                String value = arg.substring(prefix.length()).trim();
                return value.isEmpty() ? fallback : value;
            }
        }
        return fallback;
    }

    /**
     * Picks the startup geometry: saved state when it still fits a screen,
     * otherwise 90% of the primary visual bounds capped at 1280x800, centered.
     */
    private void applyWindowGeometry(Stage target, Scene scene) {
        target.initStyle(StageStyle.DECORATED);
        target.setTitle("Threat Detector");
        target.getIcons().add(new javafx.scene.image.Image(
                App.class.getResourceAsStream("/icons/icon.png")));

        List<WindowState.Area> areas = new ArrayList<>();
        for (Screen screen : Screen.getScreens()) {
            areas.add(areaOf(screen));
        }
        WindowState.Area primary = areas.isEmpty()
                ? new WindowState.Area(0, 0, 1280, 800)
                : areas.get(0);

        windowStateFile = Path.of(System.getenv("APPDATA"), "ThreatDetector", "window.state");
        if (!resetWindow) {
            savedCandidate = WindowState.load(windowStateFile).orElse(null);
        }

        Optional<WindowState.Bounds> validated = WindowState.validate(savedCandidate, areas);
        if (resetWindow) {
            boundsSource = savedCandidate == null ? "default (--reset-window, no state)" :
                    "default (--reset-window ignored " + fmt(savedCandidate) + ")";
        } else if (validated.isPresent()) {
            boundsSource = "saved";
        } else if (savedCandidate != null) {
            boundsSource = "default (saved " + fmt(savedCandidate) + " rejected: off-screen)";
        } else {
            boundsSource = "default (no saved state)";
        }

        chosenBounds = validated.orElseGet(() -> WindowState.defaultFor(primary));
        target.setScene(scene);
        target.setResizable(true);
        target.setMinWidth(Math.min(WindowState.MIN_WIDTH, primary.width()));
        target.setMinHeight(Math.min(WindowState.MIN_HEIGHT, primary.height()));
        target.setX(chosenBounds.x());
        target.setY(chosenBounds.y());
        target.setWidth(chosenBounds.width());
        target.setHeight(chosenBounds.height());
        target.setOnCloseRequest(event -> saveWindowState());

        LOG.info("WINDOW " + boundsSource + " -> " + fmt(chosenBounds)
                + " primaryVisual=" + round(primary.width()) + "x" + round(primary.height())
                + " scale=" + Screen.getPrimary().getOutputScaleX());
    }

    private static WindowState.Area areaOf(Screen screen) {
        Rectangle2D bounds = screen.getVisualBounds();
        return new WindowState.Area(
                bounds.getMinX(), bounds.getMinY(), bounds.getWidth(), bounds.getHeight());
    }

    private static String fmt(WindowState.Bounds bounds) {
        return bounds == null ? "none"
                : "x=" + round(bounds.x()) + " y=" + round(bounds.y())
                        + " w=" + round(bounds.width()) + " h=" + round(bounds.height());
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private void saveWindowState() {
        if (stage == null || smoke || compat || screenshot || !stage.isShowing()
                || stage.isMaximized() || stage.isFullScreen()) {
            return;
        }
        WindowState.Bounds bounds = new WindowState.Bounds(
                stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight());
        WindowState.save(windowStateFile, bounds);
    }

    /** Snapshot of the shown window for the smoke/perf reports. */
    private void captureWindowReport() {
        if (stage == null) {
            return;
        }
        Screen primary = Screen.getPrimary();
        Rectangle2D vb = primary.getVisualBounds();
        WindowState.Bounds current = new WindowState.Bounds(
                stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight());
        boolean inside = false;
        for (Screen screen : Screen.getScreens()) {
            if (current.fullyInside(areaOf(screen))) {
                inside = true;
                break;
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("x", stage.getX());
        report.put("y", stage.getY());
        report.put("width", stage.getWidth());
        report.put("height", stage.getHeight());
        report.put("insideVisualBounds", inside);
        report.put("visualBounds", Map.of(
                "minX", vb.getMinX(), "minY", vb.getMinY(),
                "width", vb.getWidth(), "height", vb.getHeight()));
        report.put("outputScaleX", primary.getOutputScaleX());
        report.put("outputScaleY", primary.getOutputScaleY());
        report.put("screens", Screen.getScreens().size());
        report.put("fullScreen", stage.isFullScreen());
        report.put("maximized", stage.isMaximized());
        report.put("resizable", stage.isResizable());
        report.put("stageStyle", stage.getStyle().name());
        report.put("minWidth", stage.getMinWidth());
        report.put("minHeight", stage.getMinHeight());
        report.put("source", boundsSource);
        windowReport = report;
    }

    private void onPageReady() {
        try {
            JSObject window = (JSObject) engine.executeScript("window");
            window.setMember("__tdJavaBridge", bridge);
            bridgeHost.attach(window);
            bridge.setSubscriptions(bridgeHost.subscriptions());
            bridge.attachPage();
            bridge.setPageReady(true);
            pageEverReady = true;
            if (pageReadyMs == 0) {
                pageReadyMs = (System.nanoTime() - START_NANOS) / 1_000_000;
            }
            if (navCurtain.isVisible()) {
                holdAnimations(300);
            }
            // Snapshot after the first paint so the next navigation can cover
            // the blank canvas with the page the user is leaving.
            after(Duration.millis(150), this::cachePageImage);
            LOG.info("READY page loaded at " + engine.getLocation()
                    + ", bridge attached (" + pageReadyMs + " ms since start)");

            if (smoke) {
                runSmokePhase(window);
            } else if (compat) {
                runCompatAudit(window);
            } else if (perf) {
                if (!perfStarted) {
                    perfStarted = true;
                    runPerf(window);
                }
            } else if (screenshot) {
                after(Duration.millis(700), this::runScreenshotHooks);
                after(Duration.millis(2200), () -> {
                    Path out = screenshotPath();
                    captureScreenshot(out);
                    LOG.info("SCREENSHOT " + out.toAbsolutePath());
                    AppExit.exit(0);
                });
            }
        } catch (Throwable error) {
            LOG.log(Level.SEVERE, "Could not attach bridge", error);
            if (harnessMode()) {
                failRun(error.toString());
            }
        }
    }

    private void cachePageImage() {
        if (engine.getLoadWorker().getState() != Worker.State.SUCCEEDED) {
            return;
        }
        try {
            lastPage = webView.snapshot(null, null);
        } catch (RuntimeException error) {
            LOG.log(Level.FINE, "Page snapshot unavailable", error);
        }
    }

    /**
     * Called from the shim on an internal link click, before WebKit swaps
     * documents. Taking the snapshot here means the curtain shows exactly what
     * the user last saw (scrolled, filtered) instead of an older cached frame.
     */
    private void captureNavSnapshot() {
        if (engine.getLoadWorker().getState() != Worker.State.SUCCEEDED) {
            return;
        }
        long started = System.nanoTime();
        try {
            lastPage = webView.snapshot(null, null);
            LOG.fine("NAV snapshot in " + (System.nanoTime() - started) / 1_000_000 + " ms");
        } catch (RuntimeException error) {
            LOG.log(Level.FINE, "Nav snapshot unavailable", error);
        }
    }

    private void holdAnimations(int millis) {
        try {
            engine.executeScript("window.__tdShim&&__tdShim.__hold&&__tdShim.__hold(" + millis + ")");
        } catch (RuntimeException error) {
            LOG.log(Level.FINE, "Animation hold unavailable", error);
        }
    }

    private void showNavCurtain() {
        if (!pageEverReady || lastPage == null) {
            return;
        }
        navCurtainGeneration++;
        if (navFade != null) {
            navFade.stop();
            navFade = null;
        }
        navCurtain.setOpacity(1.0);
        navCurtain.setImage(lastPage);
        navCurtain.setVisible(true);
    }

    private void hideNavCurtain() {
        int generation = navCurtainGeneration;
        after(Duration.millis(16), () -> {
            if (generation != navCurtainGeneration || !navCurtain.isVisible()) {
                return;
            }
            navFade = new FadeTransition(Duration.millis(200), navCurtain);
            navFade.setInterpolator(Interpolator.SPLINE(0.16, 0.0, 0.3, 1.0));
            navFade.setFromValue(navCurtain.getOpacity());
            navFade.setToValue(0.0);
            navFade.setOnFinished(event -> {
                if (generation == navCurtainGeneration) {
                    navCurtain.setVisible(false);
                    navCurtain.setOpacity(1.0);
                }
            });
            navFade.play();
        });
    }

    /* ================= smoke test (batch + theme + window) ================= */

    private void runSmokePhase(JSObject window) {
        switch (smokePhase) {
            case "set-dark" -> startSmoke(window);
            case "check-dark" -> {
                attachSmokeBridge(window);
                checkTheme(window, "dark");
            }
            case "check-light" -> {
                attachSmokeBridge(window);
                checkTheme(window, "light");
            }
            default -> {
                // "batch": page reloaded by a previous phase; just wait for done().
            }
        }
    }

    private void attachSmokeBridge(JSObject window) {
        if (smokeCallback == null) {
            LOG.warning("Smoke bridge missing; aborting smoke test");
            failRun("smoke bridge missing");
            return;
        }
        window.setMember("__tdSmokeBridge", smokeCallback);
    }

    private void startSmoke(JSObject window) {
        try {
            Path dataset = testDataset();
            SmokeCallback callback = new SmokeCallback(dataset, screenshotPath());
            smokeCallback = callback;
            window.setMember("__tdSmokeBridge", callback);

            // Preserve the user's appearance choice; restored after the checks.
            try {
                Object stored = engine.executeScript(
                        "window.localStorage ? localStorage.getItem('dac_settings') : null");
                originalTheme = stored == null ? null
                        : mapper.readTree(String.valueOf(stored)).path("theme").asText("system");
            } catch (Exception error) {
                originalTheme = null;
            }

            setTheme("dark");
            after(Duration.millis(600), () -> {
                smokePhase = "check-dark";
                engine.reload();
            });
        } catch (Throwable error) {
            failRun("Smoke test could not start", error);
        }
    }

    /** Applies a theme through the page's own settings API (DAC.settings.set). */
    private void setTheme(String theme) {
        engine.executeScript(Harness.SMOKE_SET_THEME.replace("__THEME__", Harness.jsLiteral(theme)));
    }

    /** Reloads the page and then asserts the resolved theme from cold storage. */
    private void checkTheme(JSObject window, String phase) {
        engine.executeScript(Harness.SMOKE_CHECK_THEME.replace("__PHASE__", Harness.jsLiteral(phase)));
    }

    private void afterThemeCheck(Map<String, Object> result) {
        String phase = String.valueOf(result.get("phase"));
        themeResults.put(phase, result);
        if ("dark".equals(phase)) {
            beginLightCheck();
        } else {
            // Restore the user's appearance choice before the batch runs.
            String restore = originalTheme == null ? "system" : originalTheme;
            if (!restore.equals("dark") && !restore.equals("light") && !restore.equals("system")) {
                restore = "system";
            }
            setTheme(restore);
            smokePhase = "batch";
            startBatch();
        }
    }

    /** After the dark check settles: switch to light, reload and check again. */
    private void beginLightCheck() {
        setTheme("light");
        after(Duration.millis(600), () -> {
            smokePhase = "check-light";
            engine.reload();
        });
    }

    private Map<String, Object> themeFailure(String error) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("phase", smokePhase.contains("dark") ? "dark" : "light");
        fallback.put("error", error);
        return fallback;
    }

    /** The original batch smoke: real front-end adapter, real events. */
    private void startBatch() {
        try {
            Path dataset = testDataset();
            String pathJson = mapper.writeValueAsString(dataset.toAbsolutePath().toString());
            engine.executeScript(Harness.SMOKE_BATCH.replace("__PATH__", pathJson));
        } catch (Throwable error) {
            failRun("Smoke batch could not start", error);
        }
    }

    /* ================= performance measurement (--perf) ================= */

    private void runPerf(JSObject window) {
        try {
            Path stress = Harness.extractResource("/testdata/stress_500.csv", "stress_500.csv");
            String csvJson = mapper.writeValueAsString(
                    Files.readString(stress, StandardCharsets.UTF_8));
            PerfCallback callback = new PerfCallback();
            window.setMember("__tdPerfBridge", callback);
            // A window behind the terminal is still measured, but bring it up
            // so GPU compositing and vsync behave like a user's session.
            stage.toFront();
            stage.requestFocus();
            perfInitialUrl = engine.getLocation();
            engine.executeScript(Harness.PERF_JS.formatted(perfReduced ? "true" : "false", csvJson));
        } catch (Throwable error) {
            failRun("Perf run could not start", error);
        }
    }

    /**
     * Fails a perf run whose document changed, after reading the evidence the
     * old page left in localStorage (phase + recent input events). Without this
     * the report could describe a page the run did not measure.
     */
    private void failPerfNavigation(String newUrl) {
        if (navFailing) {
            return;
        }
        navFailing = true;
        perfReported = true;
        LOG.severe("PERF FAIL page navigated during measurement: " + perfInitialUrl
                + " -> " + newUrl + " (phase " + perfPhase + ")");
        after(Duration.millis(500), () -> {
            String evidence = "<none>";
            try {
                Object raw = engine.executeScript("(function(){try{var v=localStorage"
                        + ".getItem('__tdPerfLastNav');localStorage.removeItem('__tdPerfLastNav');"
                        + "return v||'';}catch(e){return '';}})()");
                if (raw != null && !String.valueOf(raw).isBlank()) {
                    evidence = String.valueOf(raw);
                }
            } catch (Throwable ignored) {
                // The new document may still be loading; the failure stands.
            }
            LOG.severe("PERF NAV EVIDENCE phase=" + perfPhase + " " + evidence);
            failRun("perf run navigated: " + perfInitialUrl + " -> " + newUrl
                    + " (phase " + perfPhase + ", evidence " + evidence + ")");
        });
    }

    /** JavaScript calls this with the measured phase statistics. */
    public final class PerfCallback {
        /** Called at every phase boundary so a failure can name the phase. */
        public void phase(String name) {
            perfPhase = name;
            LOG.info("PERF PHASE " + name + " @ " + engine.getLocation());
        }

        public void report(String json) {
            perfReported = true;
            try {
                Map<String, Object> measured = mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("timestamp", System.currentTimeMillis());
                report.put("pageName", pageName);
                report.put("javaVersion", System.getProperty("java.version"));
                report.put("javaFxVersion", System.getProperty("javafx.version"));
                report.put("userAgent", engine.getUserAgent());
                report.put("prismOrder", System.getProperty("prism.order", "<default>"));
                report.put("outputScaleX", Screen.getPrimary().getOutputScaleX());
                report.put("window", windowReport);
                report.put("hostReadyMs", hostReadyMs);
                report.put("engineReadyMs", engineReadyMs);
                report.put("pageReadyMs", pageReadyMs);
                report.put("bridgeScriptCount", bridge.scriptCount());
                report.put("bridgeScriptMs", bridge.scriptNanos() / 1_000_000);
                report.put("bridgeDeliveredEvents", bridge.deliveredEvents());
                report.put("bridgeDroppedProgress", bridge.droppedProgress());
                report.put("stageShowing", stage.isShowing());
                report.put("stageFocused", stage.isFocused());
                report.put("stageIconified", stage.isIconified());
                report.putAll(measured);
                Harness.writeReport("perf-report.json", report);
                boolean navigated = Boolean.TRUE.equals(measured.get("navChanged"));
                boolean wrongPage = Boolean.FALSE.equals(measured.get("pageIsIndex"));
                if (navigated || wrongPage) {
                    LOG.severe("PERF FAIL document changed during measurement (navChanged="
                            + navigated + ", pageIsIndex=" + measured.get("pageIsIndex") + ")");
                    AppExit.exit(1);
                    return;
                }
                LOG.info("PERF report written to perf-report.json");
                AppExit.exit(0);
            } catch (Exception error) {
                failRun("Perf report failed", error);
            }
        }
    }

    /* ================= shared helpers ================= */

    private void runCompatAudit(JSObject window) {
        try {
            CompatCallback callback = new CompatCallback();
            window.setMember("__tdCompatBridge", callback);
            engine.executeScript(Harness.COMPAT_JS);
        } catch (Throwable error) {
            failRun("Compat audit could not start", error);
        }
    }

    private Path testDataset() throws Exception {
        return Harness.extractResource("/testdata/project_test_dataset.csv", "project_test_dataset.csv");
    }

    private void writeFailureReport(String message) {
        try {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("ok", false);
            report.put("error", message);
            report.put("timestamp", System.currentTimeMillis());
            Harness.writeReport("smoke-test-report.json", report);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Could not write failure report", e);
        }
    }

    /** Runs a harness and exits non-zero: reports the failure, then stops. */
    private void failRun(String message) {
        writeFailureReport(message);
        AppExit.exit(1);
    }

    /** Logs {@code error} as severe, then reports the failure and stops. */
    private void failRun(String context, Throwable error) {
        LOG.log(Level.SEVERE, context, error);
        failRun(error.toString());
    }

    /** True when any command-line verification mode is active. */
    private boolean harnessMode() {
        return smoke || compat || perf;
    }

    /** Runs {@code action} on the FX thread after {@code delay}. */
    private static void after(Duration delay, Runnable action) {
        PauseTransition pause = new PauseTransition(delay);
        pause.setOnFinished(event -> action.run());
        pause.play();
    }

    private void runScreenshotHooks() {
        try {
            if (!clickSelector.isBlank()) {
                engine.executeScript("(function(){var el=document.querySelector("
                        + Harness.jsLiteral(clickSelector) + ");if(el)el.click();})()");
            }
            if (!scrollSelector.isBlank()) {
                engine.executeScript("(function(){var el=document.querySelector("
                        + Harness.jsLiteral(scrollSelector) + ");if(el)el.scrollIntoView({block:'center'});})()");
            }
        } catch (Throwable error) {
            LOG.log(Level.WARNING, "Screenshot hook failed", error);
        }
    }

    private Path screenshotPath() {
        String page = pageName == null || pageName.isBlank() ? "index" : pageName.replace(".html", "");
        page = page.replaceAll("[^A-Za-z0-9._-]", "_");
        String file = screenshotOut == null || screenshotOut.isBlank()
                ? "screenshot-" + page + ".png"
                : screenshotOut;
        return Path.of(file).toAbsolutePath();
    }

    private void captureScreenshot(Path out) {
        try {
            WritableImage image = stage.getScene().snapshot(null);
            BufferedImage buffered = SwingFXUtils.fromFXImage(image, null);
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            ImageIO.write(buffered, "png", out.toFile());
        } catch (Throwable error) {
            LOG.log(Level.WARNING, "Could not capture screenshot", error);
        }
    }

    @Override
    public void stop() {
        saveWindowState();
        if (bridge != null) {
            bridge.close();
        }
        if (host != null) {
            host.close();
        }
    }

    /** JavaScript calls this once the batch-done event arrives. */
    public final class SmokeCallback {
        private final Path dataset;
        private final Path screenshotPath;
        private final long startedAt = System.currentTimeMillis();

        SmokeCallback(Path dataset, Path screenshotPath) {
            this.dataset = dataset;
            this.screenshotPath = screenshotPath;
        }

        /** Received from the page after a theme phase settled. */
        public void themeChecked(String json) {
            try {
                afterThemeCheck(mapper.readValue(json, new TypeReference<Map<String, Object>>() { }));
            } catch (Exception error) {
                LOG.log(Level.SEVERE, "Theme check failed", error);
                afterThemeCheck(themeFailure(String.valueOf(error)));
            }
        }

        /** Received from the page when DAC.settings was unusable. */
        public void themeError(String message) {
            LOG.warning("Theme smoke error: " + message);
            Map<String, Object> fallback = themeFailure(message);
            fallback.put("pass", false);
            themeResults.put(String.valueOf(fallback.get("phase")), fallback);
            if ("dark".equals(fallback.get("phase"))) {
                beginLightCheck();
            } else {
                smokePhase = "batch";
                startBatch();
            }
        }

        public void done(String json) {
            try {
                JsonNode payload = mapper.readTree(json);
                boolean ok = payload.path("ok").asBoolean(false);
                String backend = payload.path("backend").asText("");
                List<JsonNode> results = new ArrayList<>();
                payload.path("results").forEach(results::add);

                Map<String, Integer> levels = new LinkedHashMap<>();
                levels.put("Low", 0);
                levels.put("Medium", 0);
                levels.put("High", 0);
                levels.put("NotVerified", 0);
                for (JsonNode result : results) {
                    String level = result.path("riskLevel").asText("unknown");
                    levels.merge(level, 1, Integer::sum);
                }

                boolean expected = results.size() == 10
                        && levels.getOrDefault("Low", 0) == 2
                        && levels.getOrDefault("Medium", 0) == 2
                        && levels.getOrDefault("High", 0) == 4
                        && levels.getOrDefault("NotVerified", 0) == 2;

                captureWindowReport();
                boolean windowOk = windowReport != null
                        && Boolean.TRUE.equals(windowReport.get("insideVisualBounds"))
                        && Boolean.TRUE.equals(windowReport.get("resizable"))
                        && "DECORATED".equals(windowReport.get("stageStyle"))
                        && !Boolean.TRUE.equals(windowReport.get("fullScreen"));

                boolean themeOk = themePass("dark") && themePass("light");

                boolean pass = ok && expected && "tauri".equals(backend)
                        && windowOk && themeOk;

                captureScreenshot(screenshotPath);

                Map<String, Object> report = new LinkedHashMap<>();
                report.put("ok", pass);
                report.put("timestamp", System.currentTimeMillis());
                report.put("durationMs", System.currentTimeMillis() - startedAt);
                report.put("dataset", dataset.toAbsolutePath().toString());
                report.put("backend", backend);
                report.put("count", results.size());
                report.put("levels", levels);
                report.put("batchId", payload.path("batchId").asText(""));
                report.put("error", payload.path("error").asText(""));
                report.put("userAgent", engine.getUserAgent());
                report.put("window", windowReport);
                report.put("theme", themeResults);
                report.put("screenshot", screenshotPath.toAbsolutePath().toString());
                report.put("results", results);
                Harness.writeReport("smoke-test-report.json", report);

                LOG.info((pass ? "SMOKE PASS" : "SMOKE FAIL") + " count=" + results.size()
                        + " levels=" + levels + " backend=" + backend
                        + " windowOk=" + windowOk + " themeOk=" + themeOk);
                AppExit.exit(pass ? 0 : 1);
            } catch (Exception error) {
                failRun("Smoke report failed", error);
            }
        }

        /** Dark must be dark (low luminance), light must be light. */
        private boolean themePass(String phase) {
            Object raw = themeResults.get(phase);
            if (!(raw instanceof Map<?, ?> data)) {
                return false;
            }
            boolean attrOk = phase.equals(String.valueOf(data.get("attr")))
                    && phase.equals(String.valueOf(data.get("storedTheme")));
            Object lum = data.get("bodyLuminance");
            if (!(lum instanceof Number number)) {
                return false;
            }
            double value = number.doubleValue();
            return attrOk && ("dark".equals(phase) ? value < 0.2 : value > 0.55);
        }
    }

    /** JavaScript calls this with the compatibility JSON. */
    public final class CompatCallback {
        public void done(String json) {
            try {
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("timestamp", System.currentTimeMillis());
                report.put("userAgent", engine.getUserAgent());
                JsonNode payload = mapper.readTree(json);
                boolean storage = payload.path("localStorage").asBoolean(false);
                report.put("ok", storage);
                report.put("checks", mapper.convertValue(payload.path("checks"), new TypeReference<Map<String, Object>>() { }));
                report.put("localStorage", storage);
                report.put("frameTiming", mapper.convertValue(payload.path("frameTiming"), new TypeReference<Map<String, Object>>() { }));
                Harness.writeReport("compat-report.json", report);
                LOG.info((storage ? "COMPAT PASS" : "COMPAT FAIL: localStorage unavailable")
                        + " webkit=" + engine.getUserAgent());
                AppExit.exit(storage ? 0 : 1);
            } catch (Exception error) {
                failRun("Compat report failed", error);
            }
        }
    }

}
