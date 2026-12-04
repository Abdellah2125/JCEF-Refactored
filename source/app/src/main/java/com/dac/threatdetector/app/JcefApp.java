package com.dac.threatdetector.app;

import com.dac.threatdetector.app.bridge.Bridge;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import me.friwi.jcefmaven.CefAppBuilder;
import org.cef.CefApp;
import org.cef.CefClient;
import org.cef.CefSettings;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.callback.CefQueryCallback;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefKeyboardHandler.CefKeyEvent;
import org.cef.handler.CefKeyboardHandlerAdapter;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefMessageRouterHandlerAdapter;
import org.cef.misc.BoolRef;
import org.cef.misc.EventFlags;
import org.cef.network.CefRequest;

/**
 * Experimental Chromium (JCEF) backend. Loads the same WebHost-served UI but
 * renders it with Chromium (Blink) instead of the JavaFX WebView (WebKit).
 *
 * <p>Runs as a plain Swing window on purpose: JCEF's windowed browser
 * component is a heavyweight AWT {@code Canvas}, and JavaFX's {@code SwingNode}
 * cannot composite heavyweight components, which is what produced the black
 * window in the first attempt.
 *
 * <p>Analysis uses the same {@link Bridge} and core engine as the JavaFX build.
 * JavaScript calls arrive through {@code CefMessageRouter} and replies/events
 * are injected back into {@code window.__tdShim.__deliver}.
 */
public final class JcefApp {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36 "
            + "ThreatDetectorJCEF";

    /** Windows virtual-key codes that java.awt.event.KeyEvent does not expose. */
    private static final int VK_OEM_PLUS = 0xBB;
    private static final int VK_OEM_MINUS = 0xBD;

    /** Renderer-side guard for wheel/pinch and key events that bypass CefKeyboardHandler. */
    private static final String ZOOM_GUARD_JS =
            "(function(){if(window.__tdZoomGuard)return;window.__tdZoomGuard=true;"
            + "window.addEventListener('wheel',function(e){"
            + "if(e.ctrlKey)e.preventDefault();"
            + "},{capture:true,passive:false});"
            + "window.addEventListener('keydown',function(e){"
            + "if(!e.ctrlKey||e.altKey)return;"
            + "var k=e.key,c=e.code;"
            + "if(k==='+'||k==='-'||k==='='||k==='0'"
            + "||c==='NumpadAdd'||c==='NumpadSubtract'||c==='Numpad0')"
            + "e.preventDefault();"
            + "},true);})()";

    /** True only for opt-in JCEF verification modes. */
    private static volatile boolean verifyMode;
    private static final AtomicBoolean verificationFinished = new AtomicBoolean();
    private static volatile long jcefStartNanos;

    private JcefApp() {
    }

    /** Entry point used by {@link Launcher} when {@code --jcef} is passed. */
    public static void start(String[] args) {
        jcefStartNanos = System.nanoTime();
        boolean devtools = java.util.Arrays.asList(args).contains("--devtools");
        String verifyUrl = null;
        for (String arg : args) {
            if (arg != null && arg.startsWith("--verify-url=")) {
                verifyUrl = arg.substring("--verify-url=".length());
            }
        }
        boolean verifyBatch = java.util.Arrays.asList(args).contains("--verify-batch");
        boolean verifyPerf = java.util.Arrays.asList(args).contains("--perf-jcef");
        final String target = verifyUrl;
        int verificationModes = (target != null ? 1 : 0) + (verifyBatch ? 1 : 0)
                + (verifyPerf ? 1 : 0);
        if (verificationModes > 1) {
            System.err.println("Use only one of --verify-url, --verify-batch or --perf-jcef.");
            return;
        }
        verifyMode = verificationModes == 1;
        if (verifyMode) {
            armVerificationWatchdog();
        }
        // Building the CEF runtime can extract/download ~100 MB on first run.
        // Do it off the EDT so the JVM never looks hung.
        Thread bootstrap = new Thread(() -> {
            try {
                String verifyCsv = verifyBatch
                        ? Files.readString(Harness.extractResource("/testdata/project_test_dataset.csv",
                                "jcef-verify-dataset.csv"), StandardCharsets.UTF_8)
                        : null;
                String perfCsv = verifyPerf
                        ? Files.readString(Harness.extractResource("/testdata/stress_500.csv",
                                "jcef-perf-stress-500.csv"), StandardCharsets.UTF_8)
                        : null;
                CefApp app = buildCefApp(devtools);
                SwingUtilities.invokeLater(() -> showWindow(app, target, verifyCsv, perfCsv));
            } catch (Throwable error) {
                error.printStackTrace();
                if (verifyMode) {
                    failVerification("JCEF bootstrap failed: " + error);
                } else {
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                            null,
                            "Chromium (JCEF) failed to start:\n" + error,
                            "Threat Detector",
                            JOptionPane.ERROR_MESSAGE));
                }
            }
        }, "jcef-bootstrap");
        bootstrap.setDaemon(false);
        bootstrap.start();
    }

    private static CefApp buildCefApp(boolean devtools) throws Exception {
        CefAppBuilder builder = new CefAppBuilder();

        // Reuse the CEF bundle already unpacked by the first JCEF run; keep the
        // browser profile in the app's own writable dir. The packaged installer
        // points td.jcef.dir at the bundle shipped next to the launcher.
        File installDir = new File(System.getProperty("td.jcef.dir",
                new File(System.getProperty("user.home"), ".jcef").getPath()));
        File dataDir = new File(System.getenv("LOCALAPPDATA"), "ThreatDetector/jcef/profile");
        installDir.mkdirs();
        dataDir.mkdirs();
        builder.setInstallDir(installDir);
        if (System.getProperty("td.jcef.dir") != null) {
            // Packaged installs ship the extracted CEF bundle; never download.
            builder.setSkipInstallation(true);
        }

        CefSettings settings = builder.getCefSettings();
        settings.user_agent = USER_AGENT + " " + WindowsTheme.userAgentMarker();
        settings.cache_path = dataDir.getAbsolutePath();
        settings.root_cache_path = dataDir.getAbsolutePath();
        settings.log_file = new File(dataDir, "cef.log").getAbsolutePath();
        settings.log_severity = CefSettings.LogSeverity.LOGSEVERITY_INFO;
        settings.windowless_rendering_enabled = false;
        if (devtools) {
            // Opt-in only: exposes a localhost CDP endpoint for debugging.
            settings.remote_debugging_port = 9222;
        }

        // This machine exposes no usable GPU adapter to CEF, so pin Chromium
        // to software rendering. The HKCU\Software\Chromium "usagestats"
        // warning is benign (chromiumembedded/java-cef#505) and unrelated.
        builder.addJcefArgs(
                "--disable-gpu",
                "--disable-gpu-compositing",
                "--use-angle=swiftshader",
                "--disable-features=Vulkan",
                "--disable-pinch",
                "--no-sandbox",
                "--disable-background-networking",
                "--disable-component-update",
                "--no-default-browser-check",
                "--disable-sync",
                "--disable-restore-session-state");
        if (devtools) {
            builder.addJcefArgs("--remote-debugging-port=9222");
        }

        return builder.build();
    }

    private static void showWindow(CefApp app, String verifyUrl, String verifyCsv, String perfCsv) {
        try {
            WebHost host = WebHost.start();
            String url = host.baseUrl() + "index.html?jcef=1";

            JFrame frame = new JFrame("Threat Detector (Chromium/JCEF)");
            frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
            frame.setMinimumSize(new Dimension(900, 600));
            frame.setSize(1152, 700);
            frame.setLocationRelativeTo(null);

            JcefBridgeHost bridgeHost = new JcefBridgeHost(frame);
            Bridge bridge = new Bridge(bridgeHost);
            ObjectMapper mapper = new ObjectMapper();

            CefClient client = app.createClient();
            client.addDisplayHandler(new CefDisplayHandlerAdapter() {
                @Override
                public boolean onConsoleMessage(CefBrowser browser, CefSettings.LogSeverity level,
                        String message, String source, int line) {
                    if (level == CefSettings.LogSeverity.LOGSEVERITY_ERROR
                            || level == CefSettings.LogSeverity.LOGSEVERITY_WARNING) {
                        System.err.println("[jcef console] " + level + " " + source + ":" + line
                                + " " + message);
                    }
                    return false;
                }
            });
            client.addKeyboardHandler(new CefKeyboardHandlerAdapter() {
                @Override
                public boolean onPreKeyEvent(CefBrowser browser, CefKeyEvent event,
                        BoolRef isKeyboardShortcut) {
                    int modifiers = event.modifiers;
                    if (event.type == CefKeyEvent.EventType.KEYEVENT_KEYUP
                            || (modifiers & EventFlags.EVENTFLAG_CONTROL_DOWN) == 0
                            || (modifiers & EventFlags.EVENTFLAG_ALT_DOWN) != 0
                            || !isZoomKey(event.windows_key_code)) {
                        return false;
                    }
                    browser.setZoomLevel(0.0);
                    if (isKeyboardShortcut != null) {
                        isKeyboardShortcut.set(true);
                    }
                    return true;
                }
            });
            CefMessageRouter router = CefMessageRouter.create(
                    new QueryHandler(bridge, mapper));
            client.addMessageRouter(router);
            client.addLoadHandler(new CefLoadHandlerAdapter() {
                @Override
                public void onLoadStart(CefBrowser browser, CefFrame frame,
                        CefRequest.TransitionType type) {
                    if (frame != null && frame.isMain()) {
                        browser.setZoomLevel(0.0);
                        bridge.setPageReady(false);
                    }
                }

                @Override
                public void onLoadEnd(CefBrowser browser, CefFrame frame, int httpStatusCode) {
                    if (frame == null || !frame.isMain()) {
                        return;
                    }
                    bridgeHost.attach(browser);
                    browser.setZoomLevel(0.0);
                    browser.executeJavaScript(ZOOM_GUARD_JS, browser.getURL(), 0);
                    bridge.attachPage();
                    bridge.setPageReady(true);
                    // The shim has been live since <head>; tell Java which
                    // analysis events the page actually listens to.
                    browser.executeJavaScript(
                            "(function(){try{var s=window.__tdShim;"
                            + "if(s&&window.__tdJavaBridge&&window.__tdJavaBridge.sync)"
                            + "window.__tdJavaBridge.sync(s.__subs());}catch(e){}})()",
                            browser.getURL(),
                            0);
                    if (verifyUrl != null) {
                        runVerification(browser, verifyUrl, mapper);
                    } else if (verifyCsv != null) {
                        runBatchVerification(browser, verifyCsv, mapper);
                    } else if (perfCsv != null) {
                        frame.toFront();
                        frame.requestFocus();
                        runJcefPerformance(browser, perfCsv, mapper);
                    }
                }
            });

            CefBrowser browser = client.createBrowser(url, false, false);
            bridgeHost.attach(browser);

            JPanel content = new JPanel(new BorderLayout());
            content.add(browser.getUIComponent(), BorderLayout.CENTER);
            frame.setContentPane(content);

            frame.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent event) {
                    // Stop accepting/delivering page work before tearing down
                    // the browser and its host. This also interrupts active
                    // bridge workers so batch cancellation can propagate.
                    bridge.setPageReady(false);
                    bridge.close();
                    bridgeHost.detach();
                    browser.close(true);
                    frame.dispose();
                    client.dispose();
                    app.dispose();
                    host.close();
                }
            });
            frame.setVisible(true);
        } catch (Throwable error) {
            error.printStackTrace();
            if (verifyMode) {
                failVerification("JCEF window failed: " + error);
            } else {
                JOptionPane.showMessageDialog(
                        null,
                        "Chromium (JCEF) window failed:\n" + error,
                        "Threat Detector",
                        JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private static boolean isZoomKey(int keyCode) {
        return keyCode == KeyEvent.VK_0
                || keyCode == KeyEvent.VK_NUMPAD0
                || keyCode == KeyEvent.VK_ADD
                || keyCode == KeyEvent.VK_SUBTRACT
                || keyCode == KeyEvent.VK_EQUALS
                || keyCode == KeyEvent.VK_MINUS
                || keyCode == KeyEvent.VK_PLUS
                || keyCode == VK_OEM_PLUS
                || keyCode == VK_OEM_MINUS;
    }

    /**
     * Opt-in release check ({@code --verify-url=...}): runs one analysis through
     * the loaded page, writes the JSON result to a file and exits the process.
     * Normal runs never touch this path.
     */
    private static void runVerification(CefBrowser browser, String url, ObjectMapper mapper) {
        String quoted;
        try {
            quoted = mapper.writeValueAsString(url);
        } catch (Exception error) {
            failVerification("Could not prepare URL verification: " + error);
            return;
        }
        String script =
                "(function(){var tries=0;"
                + "function send(o){try{window.cefQuery({request:JSON.stringify(o),"
                + "persistent:false,onSuccess:function(){},onFailure:function(){}});}catch(e){}}"
                + "function done(o){o.href=location.href;o.title=document.title;"
                + "o.readyState=document.readyState;"
                + "o.bodyText=String((document.body&&document.body.innerText)||'').slice(0,300);"
                + "send({v:JSON.stringify(o)});}"
                + "function run(){"
                + "if(!(window.TD&&TD.services&&TD.services.analysis)){"
                + "if(++tries<100){setTimeout(run,200);}"
                + "else{done({ok:false,error:'TD.services.analysis missing'});}return;}"
                + "TD.services.analysis.analyze(" + quoted
                + ",{inputType:'url',timeoutMs:20000})"
                + ".then(function(r){done({ok:true,result:r});})"
                + ".catch(function(e){done({ok:false,error:String((e&&e.message)||e)});});}"
                + "run();})()";
        browser.executeJavaScript(script, browser.getURL(), 0);
    }

    /**
     * Exercises the actual Chromium page, Java bridge, CSV parser, concurrent
     * engine, event stream, and live batch rows using the bundled 10-row fixture.
     */
    private static void runBatchVerification(CefBrowser browser, String csvContent,
            ObjectMapper mapper) {
        String quotedContent;
        try {
            quotedContent = mapper.writeValueAsString(csvContent);
        } catch (Exception error) {
            failVerification("Could not prepare CSV verification: " + error);
            return;
        }
        String script =
                "(function(){"
                + "var starts=[],results=[],progress=[],sequence=0,finished=false,startedAt=Date.now(),info=null;"
                + "function send(o){try{window.cefQuery({request:JSON.stringify({v:JSON.stringify(o)}),"
                + "persistent:false,onSuccess:function(){},onFailure:function(){}});}catch(e){}}"
                + "var originalAnalyzeCsvContent=TD.services.analysis.analyzeCsvContent;"
                + "function finish(o){if(finished)return;finished=true;"
                + "TD.services.analysis.analyzeCsvContent=originalAnalyzeCsvContent;"
                + "o.href=String(location.href);o.title=document.title;"
                + "o.readyState=document.readyState;o.durationMs=Date.now()-startedAt;"
                + "o.backend=TD.services.analysis.backend;o.started=starts.length;"
                + "o.completed=results.length;o.progressEvents=progress.length;"
                + "send(o);}"
                + "var startOrder=Object.create(null),doneOrder=Object.create(null);TD.events.on('analysis:item-start',function(p){if(p&&p.id!=null){var id=String(p.id);starts.push(id);startOrder[id]=++sequence;}});"
                + "TD.events.on('analysis:item-done',function(p){if(p&&p.result){var id=String(p.result.id);doneOrder[id]=++sequence;results.push(p.result);}});"
                + "TD.events.on('analysis:progress',function(p){progress.push(p||{});});"
                + "function verifyClearDuringRead(done){try{var input=document.getElementById('csv-file-input'),clear=document.getElementById('btn-clear');"
                + "if(!input||!clear||typeof DataTransfer!=='function'||typeof File!=='function')throw new Error('Clear/File APIs unavailable');"
                + "var current=TD.services.analysis.analyzeCsvContent,calls=0;TD.services.analysis.analyzeCsvContent=function(){calls++;return current.apply(this,arguments);};"
                + "var transfer=new DataTransfer();transfer.items.add(new File(['id,input_type,content\\n1,URL,https://example.com'],'clear-before-read.csv',{type:'text/csv'}));"
                + "input.files=transfer.files;input.dispatchEvent(new Event('change',{bubbles:true}));clear.click();"
                + "setTimeout(function(){TD.services.analysis.analyzeCsvContent=current;var list=document.getElementById('batch-list');"
                + "done(calls===0&&list&&list.getAttribute('data-row-count')==='0');},300);}catch(e){done(false);}}"
                + "TD.events.on('analysis:batch-done',function(batch){setTimeout(function(){"
                + "var levels={Low:0,Medium:0,High:0,NotVerified:0,unknown:0};"
                + "var seen=Object.create(null),unique=true,sequenceOk=true;"
                + "var uniqueStarts=Object.keys(startOrder).length;"
                + "results.forEach(function(r){var level=String(r.riskLevel||'unknown');"
                + "if(Object.prototype.hasOwnProperty.call(levels,level))levels[level]++;else levels.unknown++;"
                + "var id=String(r.id==null?'':r.id);if(seen[id])unique=false;seen[id]=true;"
                + "if(!startOrder[id]||!doneOrder[id]||startOrder[id]>=doneOrder[id])sequenceOk=false;});var lastProgress=progress.length?progress[progress.length-1]:null;"
                + "var list=document.getElementById('batch-list');"
                + "var uiRows=list?parseInt(list.getAttribute('data-row-count')||'0',10):0;"
                + "var domRows=list?list.querySelectorAll('.batch-row').length:0;"
                + "var pending=list?list.querySelectorAll('.batch-row[data-risk=pending]').length:-1;"
                + "var ok=TD.services.analysis.backend==='tauri'&&batch&&batch.count===10"
                + "&&info&&info.total===10&&batch.batchId===info.batchId&&starts.length===10&&uniqueStarts===10&&results.length===10&&progress.length>0&&lastProgress&&lastProgress.done===10&&lastProgress.total===10&&unique&&sequenceOk"
                + "&&levels.Low===2&&levels.Medium===2&&levels.High===4&&levels.NotVerified===2"
                + "&&levels.unknown===0&&uiRows===10&&domRows===10&&pending===0;"
                + "var report={ok:ok,error:ok?'': 'JCEF batch assertions failed',batchId:batch&&batch.batchId,"
                + "batchCount:batch&&batch.count,levels:levels,uniqueResultIds:unique,"
                + "uniqueStartIds:uniqueStarts,startBeforeDone:sequenceOk,finalProgress:lastProgress,uiRows:uiRows,domRows:domRows,pendingRows:pending};"
                + "if(!ok){finish(report);return;}verifyClearDuringRead(function(clearOk){report.clearDuringFileRead=clearOk;report.ok=clearOk;"
                + "if(!clearOk)report.error='Clear did not invalidate the in-flight FileReader';finish(report);});"
                + "},500);});"
                + "setTimeout(function(){finish({ok:false,error:'JCEF batch smoke timed out'});},60000);"
                + "setTimeout(function(){try{"
                + "var input=document.getElementById('csv-file-input');"
                + "if(!input||typeof DataTransfer!=='function'||typeof File!=='function')"
                + "throw new Error('File input, DataTransfer or File API unavailable');"
                + "TD.services.analysis.analyzeCsvContent=function(name,content,options){"
                + "return originalAnalyzeCsvContent.call(this,name,content,options).then(function(v){info=v;return v;});};"
                + "var transfer=new DataTransfer();"
                + "transfer.items.add(new File([" + quotedContent + "],'project_test_dataset.csv',{type:'text/csv'}));"
                + "input.files=transfer.files;input.dispatchEvent(new Event('change',{bubbles:true}));"
                + "}catch(e){finish({ok:false,error:String((e&&e.message)||e)});}},300);"
                + "})()";
        browser.executeJavaScript(script, browser.getURL(), 0);
    }


    /**
     * Runs the shared 500-row performance harness inside the real Chromium/JCEF
     * page. The same workload and UI phases as JavaFX are retained, but the
     * result is returned through CefMessageRouter and tagged as JCEF.
     */
    private static void runJcefPerformance(CefBrowser browser, String csvContent,
            ObjectMapper mapper) {
        try {
            String quotedCsv = mapper.writeValueAsString(csvContent);
            String script = Harness.PERF_JS.formatted("false", quotedCsv);
            String reportCall = "window.__tdPerfBridge.report(JSON.stringify(out));";
            if (!script.contains(reportCall)) {
                throw new IllegalStateException("Shared performance harness report hook changed");
            }
            long pageReadyMs = (System.nanoTime() - jcefStartNanos) / 1_000_000L;
            String reportHook =
                    "out.runtime='JCEF';"
                    + "out.pageReadyMs=" + pageReadyMs + ";"
                    + "out.userAgent=navigator.userAgent;"
                    + "out.viewport={width:window.innerWidth,height:window.innerHeight};"
                    + "if(out.batch500&&out.batch500.durationMs>0)"
                    + "out.batch500.itemsPerSecond=Math.round(50000000/out.batch500.durationMs)/100;"
                    + "out.ok=!!(out.pageIsIndex&&!out.navChanged&&out.batch500"
                    + "&&out.batch500.itemEvents===500&&out.batch500.renderedRows===500"
                    + "&&out.scroll500&&out.batch500Look"
                    + "&&out.batch500Look['0']===true&&out.batch500Look['1']===true"
                    + "&&out.batch500Look['250']===true&&out.batch500Look['499']===true);"
                    + "out.error=out.ok?'':'JCEF performance assertions failed';"
                    + "window.cefQuery({request:JSON.stringify({v:JSON.stringify(out)}),"
                    + "persistent:false,onSuccess:function(){},"
                    + "onFailure:function(id,msg){console.error('JCEF perf report failed',id,msg);}});";
            script = script.replace(reportCall, reportHook);
            browser.executeJavaScript(script, browser.getURL(), 0);
        } catch (Throwable error) {
            failVerification("JCEF performance harness could not start: " + error);
        }
    }

    /** Starts a hard timeout so a broken CEF startup/bridge cannot hang CI indefinitely. */
    private static void armVerificationWatchdog() {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(180_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            failVerification("JCEF verification timed out before returning a result");
        }, "jcef-verification-watchdog");
        watchdog.setDaemon(false);
        watchdog.start();
    }

    private static void failVerification(String message) {
        try {
            String payload = new ObjectMapper().writeValueAsString(
                    java.util.Map.of("ok", false, "error", message));
            terminateVerification(payload, 1);
        } catch (Exception error) {
            terminateVerification("{\"ok\":false,\"error\":\"Verification failed\"}", 1);
        }
    }

    /** Writes a verification payload and ends the process without CEF teardown stalls. */
    private static void finishVerification(String payload) {
        boolean ok = false;
        try {
            ok = new ObjectMapper().readTree(payload).path("ok").asBoolean(false);
        } catch (Exception ignored) {
            // Malformed verification output is a failure.
        }
        terminateVerification(payload, ok ? 0 : 1);
    }

    private static void terminateVerification(String payload, int exitCode) {
        if (!verificationFinished.compareAndSet(false, true)) {
            return;
        }
        System.out.println("VERIFY_RESULT=" + payload);
        System.out.flush();
        String path = System.getProperty("td.verify.out",
                new File(System.getProperty("java.io.tmpdir"), "td-verify.json").getPath());
        try {
            java.nio.file.Files.writeString(java.nio.file.Path.of(path), payload,
                    java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("VERIFY_FILE=" + path);
        } catch (Exception error) {
            System.err.println("VERIFY_WRITE_FAILED=" + error);
        }
        Thread exit = new Thread(() -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            Runtime.getRuntime().halt(exitCode);
        }, "verify-exit");
        exit.setDaemon(true);
        exit.start();
    }

    /**
     * Receives the same call/subscribe/sync envelopes the JavaFX bridge exposes
     * as JSObject members, and acknowledges them immediately. Actual replies are
     * delivered asynchronously by {@link Bridge} through the page shim.
     */
    private static final class QueryHandler extends CefMessageRouterHandlerAdapter {

        private final Bridge bridge;
        private final ObjectMapper mapper;

        QueryHandler(Bridge bridge, ObjectMapper mapper) {
            this.bridge = bridge;
            this.mapper = mapper;
        }

        @Override
        public boolean onQuery(CefBrowser browser, CefFrame frame, long queryId,
                String request, boolean persistent, CefQueryCallback callback) {
            try {
                JsonNode message = mapper.readTree(request == null ? "{}" : request);
                if (message.hasNonNull("r")) {
                    bridge.call(
                            message.path("r").asText(),
                            message.path("c").asText(),
                            message.path("a").asText("{}"));
                } else if (message.hasNonNull("s")) {
                    bridge.subscribe(
                            message.path("s").asText(),
                            message.path("on").asBoolean(false));
                } else if (message.hasNonNull("v")) {
                    if (verifyMode) {
                        finishVerification(message.path("v").asText());
                    }
                } else if (message.path("subs").isArray()) {
                    bridge.setSubscriptions(message.path("subs").toString());
                }
                callback.success("{}");
            } catch (Throwable error) {
                String text = error.getMessage();
                callback.failure(0, text == null || text.isEmpty()
                        ? error.getClass().getSimpleName() : text);
            }
            return true;
        }
    }
}
