package io.percy.selenium;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.remote.DesiredCapabilities;
import org.openqa.selenium.remote.HttpCommandExecutor;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.remote.SessionId;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Snapshot data (page and cookies) may only go to a server that proves it holds
 * this run's secret. The CLI is faked with an in-process {@link HttpServer}.
 */
public class SnapshotDestinationTest {
    // A made-up value, not a real credential.
    private static final String RUN_SECRET = "unit-test-run-secret-0123456789abcdef";
    private static final String COOKIE_VALUE = "cookie-value-for-test";

    private FakeCli cli;
    private Object originalAddress;
    private Object originalSecret;
    private Object originalStrict;

    @BeforeEach
    public void startFakeCli() throws Exception {
        cli = new FakeCli("web");
        originalAddress = swapStatic("PERCY_SERVER_ADDRESS", cli.address());
        originalSecret = swapStatic("PERCY_SERVER_TOKEN", RUN_SECRET);
        originalStrict = swapStatic("PERCY_REQUIRE_SERVER_IDENTITY", false);
    }

    @AfterEach
    public void stopFakeCli() throws Exception {
        swapStatic("PERCY_SERVER_ADDRESS", originalAddress);
        swapStatic("PERCY_SERVER_TOKEN", originalSecret);
        swapStatic("PERCY_REQUIRE_SERVER_IDENTITY", originalStrict);
        cli.stop();
    }

    @Test
    public void snapshotIsNotSentWhenListenerStopsProvingIdentity() throws Exception {
        Percy percy = webPercy(mockDriver());
        cli.proof = nonce -> Collections.<String>emptyList();

        JSONObject[] result = new JSONObject[1];
        String output = captureOutput(() -> result[0] = percy.snapshot("after_takeover"));

        assertEquals(0, cli.snapshots.size());
        assertNull(result[0]);
        assertTrue(output.contains("could not prove it is this run's Percy CLI"), output);
        assertFalse(output.contains(RUN_SECRET));
        assertFalse(output.contains(COOKIE_VALUE));
    }

    @Test
    public void serializerIsNotFetchedFromAListenerThatStopsProvingIdentity() throws Exception {
        Percy percy = spy(new Percy(mockDriver()));
        cli.proof = nonce -> Collections.<String>emptyList();

        String output = captureOutput(() -> percy.snapshot("after_takeover"));

        assertEquals(0, cli.domFetches);
        assertEquals(0, cli.snapshots.size());
        assertFalse(isEnabled(percy));
        assertTrue(output.contains("could not prove it is this run's Percy CLI"), output);
    }

    @Test
    public void serializerIsFetchedFromAProvenListener() throws Exception {
        Percy percy = spy(new Percy(mockDriver()));

        assertNotNull(percy.snapshot("proven_serializer"));

        assertEquals(1, cli.domFetches);
        assertEquals(1, cli.snapshots.size());
    }

    @Test
    public void snapshotIsSentWhenListenerProvesIdentity() throws Exception {
        Percy percy = webPercy(mockDriver());

        JSONObject result = percy.snapshot("proven");

        assertNotNull(result);
        assertEquals(1, cli.snapshots.size());
        assertTrue(cli.snapshots.get(0).contains(COOKIE_VALUE));
        // One challenge at startup, one before the send, each with a fresh nonce.
        assertEquals(2, cli.nonces.size());
        assertNotEquals(cli.nonces.get(0), cli.nonces.get(1));
        for (String nonce : cli.nonces) {
            assertTrue(nonce.matches("[0-9a-f]{32}"), nonce);
        }
    }

    @Test
    public void requestWithoutRunSecretSendsAsBefore() throws Exception {
        swapStatic("PERCY_SERVER_TOKEN", null);
        resetUnverifiedWarning();

        String output = captureOutput(() -> {
            Percy percy = webPercy(mockDriver());
            assertNotNull(percy.snapshot("no_secret"));
            webPercy(mockDriver());
        });

        assertEquals(1, cli.snapshots.size());
        assertTrue(cli.snapshots.get(0).contains(COOKIE_VALUE));
        // Only the two constructor healthchecks, neither carrying a challenge.
        assertEquals(2, cli.healthchecks);
        assertEquals(0, cli.nonces.size());
        assertEquals(1, output.split("was not verified", -1).length - 1, output);
    }

    @Test
    public void strictModeWithoutRunSecretDisablesPercy() throws Exception {
        swapStatic("PERCY_SERVER_TOKEN", null);
        swapStatic("PERCY_REQUIRE_SERVER_IDENTITY", true);
        RemoteWebDriver driver = mockDriver();

        Percy percy = webPercy(driver);

        assertNull(percy.snapshot("strict"));
        assertEquals(0, cli.snapshots.size());
        verify((JavascriptExecutor) driver, never()).executeScript(anyString());
    }

    @Test
    public void unreachableServerSkipsSnapshotButKeepsPercyEnabled() throws Exception {
        Percy percy = webPercy(mockDriver());
        cli.stop();

        JSONObject[] result = new JSONObject[1];
        String output = captureOutput(() -> result[0] = percy.snapshot("unreachable"));

        assertNull(result[0]);
        assertTrue(output.contains("Could not post snapshot unreachable"), output);
        assertTrue(isEnabled(percy));
    }

    @Test
    public void listenerThatNeverProvesIdentityIsRefusedAtStartup() throws Exception {
        cli.proof = nonce -> Collections.<String>emptyList();
        RemoteWebDriver driver = mockDriver();

        Percy percy = new Percy(driver);

        assertFalse(isEnabled(percy));
        assertNull(percy.snapshot("squatter"));
        assertEquals(0, cli.snapshots.size());
        verify((JavascriptExecutor) driver, never()).executeScript(anyString());
    }

    @Test
    public void replayedProofIsRefused() throws Exception {
        List<String> first = new ArrayList<>();
        cli.proof = nonce -> {
            if (first.isEmpty()) {
                first.add(hmac(nonce));
            }
            return first;
        };
        Percy percy = webPercy(mockDriver());
        assertTrue(isEnabled(percy));

        assertNull(percy.snapshot("replay"));
        assertEquals(0, cli.snapshots.size());
    }

    @Test
    public void malformedProofsAreRefused() throws Exception {
        List<Function<String, String>> mutations = Arrays.asList(
            proof -> "",
            proof -> proof.substring(0, 63),
            proof -> proof.toUpperCase(),
            proof -> proof.substring(0, 32) + "  " + proof.substring(32),
            proof -> proof + " 0",
            proof -> RUN_SECRET
        );
        for (int i = 0; i < mutations.size(); i++) {
            Function<String, String> mutation = mutations.get(i);
            cli.proof = validProof();
            Percy percy = webPercy(mockDriver());
            cli.proof = nonce -> Collections.singletonList(mutation.apply(hmac(nonce)));

            assertNull(percy.snapshot("mutation_" + i), "mutation " + i);
            assertEquals(0, cli.snapshots.size(), "mutation " + i);
            assertFalse(isEnabled(percy), "mutation " + i);
        }
    }

    @Test
    public void proofHeaderSentTwiceIsRefused() throws Exception {
        for (boolean validFirst : new boolean[] { true, false }) {
            cli.proof = validProof();
            Percy percy = webPercy(mockDriver());
            cli.proof = nonce -> validFirst
                ? Arrays.asList(hmac(nonce), "0000")
                : Arrays.asList("0000", hmac(nonce));

            assertNull(percy.snapshot("twice"));
            assertEquals(0, cli.snapshots.size());
        }
    }

    @Test
    public void redirectedChallengeIsRefused() throws Exception {
        FakeCli genuine = new FakeCli("web");
        try {
            Percy percy = webPercy(mockDriver());
            cli.redirectTo = genuine.address();

            assertNull(percy.snapshot("redirect"));
            assertEquals(0, cli.snapshots.size());
            assertEquals(0, genuine.snapshots.size());
            assertEquals(0, genuine.healthchecks);
        } finally {
            genuine.stop();
        }
    }

    @Test
    public void redirectedChallengeIsRefusedAtStartup() throws Exception {
        FakeCli genuine = new FakeCli("web");
        try {
            cli.redirectTo = genuine.address();

            assertFalse(isEnabled(new Percy(mockDriver())));
            assertEquals(0, genuine.healthchecks);
        } finally {
            genuine.stop();
        }
    }

    @Test
    public void validProofOnNon200ResponseIsRefused() throws Exception {
        for (int status : new int[] { 201, 401, 500 }) {
            cli.status = 200;
            Percy percy = webPercy(mockDriver());
            cli.status = status;

            assertNull(percy.snapshot("status_" + status));
            assertEquals(0, cli.snapshots.size());
            assertFalse(isEnabled(percy));
        }
    }

    @Test
    public void automateScreenshotIsNotSentToUnprovenListener() throws Exception {
        cli.sessionType = "automate";
        RemoteWebDriver driver = mockDriver();
        HttpCommandExecutor executor = mock(HttpCommandExecutor.class);
        when(executor.getAddressOfRemoteServer()).thenReturn(new URL("https://hub.example.com/wd/hub"));
        when(driver.getSessionId()).thenReturn(new SessionId("destination-test"));
        when(driver.getCommandExecutor()).thenReturn(executor);
        when(driver.getCapabilities()).thenReturn(new DesiredCapabilities());
        Cache.CACHE_MAP.clear();
        Percy percy = new Percy(driver);

        percy.screenshot("proven_screenshot");
        assertEquals(1, cli.screenshots.size());

        cli.proof = nonce -> Collections.<String>emptyList();
        assertNull(percy.screenshot("unproven_screenshot"));
        assertEquals(1, cli.screenshots.size());
    }

    @Test
    public void responsiveCaptureIsNotSentToUnprovenListener() throws Exception {
        RemoteWebDriver driver = mockDriver();
        Percy percy = webPercy(driver);
        setField(percy, "eligibleWidths", new JSONObject().put("default", 1280));
        setField(percy, "cliConfig",
            new JSONObject().put("snapshot", new JSONObject().put("responsiveSnapshotCapture", true)));
        Map<String, Object> capture = new HashMap<>();
        capture.put("cookies", COOKIE_VALUE);
        doReturn(Arrays.asList(capture, capture)).when(percy).captureResponsiveDom(eq(driver), anySet(), anyMap());
        cli.proof = nonce -> Collections.<String>emptyList();

        assertNull(percy.snapshot("responsive"));

        verify(percy).captureResponsiveDom(eq(driver), anySet(), anyMap());
        assertEquals(0, cli.snapshots.size());
    }

    @Test
    public void nothingIsSentAfterARefusal() throws Exception {
        Percy percy = webPercy(mockDriver());
        cli.proof = nonce -> Collections.<String>emptyList();
        assertNull(percy.snapshot("refused"));
        int healthchecks = cli.healthchecks;

        cli.proof = validProof();
        assertNull(percy.snapshot("second"));
        assertEquals(0, cli.snapshots.size());
        assertEquals(healthchecks, cli.healthchecks);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static RemoteWebDriver mockDriver() {
        RemoteWebDriver driver = mock(RemoteWebDriver.class);
        WebDriver.Options options = mock(WebDriver.Options.class);
        when(driver.manage()).thenReturn(options);
        when(options.getCookies()).thenReturn(
            new HashSet<>(Collections.singletonList(new Cookie("session_id", COOKIE_VALUE))));
        when(driver.getCurrentUrl()).thenReturn("https://app.example.com");
        when(driver.findElements(By.tagName("iframe"))).thenReturn(Collections.<WebElement>emptyList());
        when(((JavascriptExecutor) driver).executeScript(anyString())).thenReturn(new HashMap<String, Object>());
        return driver;
    }

    private static Percy webPercy(RemoteWebDriver driver) {
        try {
            Percy percy = spy(new Percy(driver));
            setField(percy, "domJs", "window.PercyDOM = window.PercyDOM || {};");
            return percy;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Function<String, List<String>> validProof() {
        return nonce -> Collections.singletonList(hmac(nonce));
    }

    private static String hmac(String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(RUN_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            StringBuilder hex = new StringBuilder();
            for (byte b : mac.doFinal(nonce.getBytes(StandardCharsets.US_ASCII))) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String captureOutput(Runnable action) {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buffer, true));
            action.run();
        } finally {
            System.setOut(original);
        }
        return buffer.toString();
    }

    // Tolerates a missing field, so that without the fix the tests fail on what
    // is sent rather than on setup.
    private static Object swapStatic(String name, Object value) throws Exception {
        try {
            Field field = Percy.class.getDeclaredField(name);
            field.setAccessible(true);
            Object previous = field.get(null);
            field.set(null, value);
            return previous;
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    private static void resetUnverifiedWarning() throws Exception {
        try {
            Field field = Percy.class.getDeclaredField("unverifiedServerWarned");
            field.setAccessible(true);
            ((AtomicBoolean) field.get(null)).set(false);
        } catch (NoSuchFieldException e) {
            // Without the fix there is no warning to reset.
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = Percy.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static boolean isEnabled(Percy percy) throws Exception {
        Field field = Percy.class.getDeclaredField("isPercyEnabled");
        field.setAccessible(true);
        return (boolean) field.get(percy);
    }

    /** A fake CLI whose healthcheck answer can change between requests. */
    private static class FakeCli {
        volatile Function<String, List<String>> proof = validProof();
        volatile int status = 200;
        volatile String redirectTo;
        volatile String sessionType;
        volatile int healthchecks;
        volatile int domFetches;
        final List<String> nonces = new CopyOnWriteArrayList<>();
        final List<String> snapshots = new CopyOnWriteArrayList<>();
        final List<String> screenshots = new CopyOnWriteArrayList<>();
        private final HttpServer server;

        FakeCli(String sessionType) throws IOException {
            this.sessionType = sessionType;
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/percy/healthcheck", this::healthcheck);
            server.createContext("/percy/snapshot", exchange -> receive(exchange, snapshots));
            server.createContext("/percy/automateScreenshot", exchange -> receive(exchange, screenshots));
            server.createContext("/percy/dom.js", exchange -> {
                domFetches++;
                respond(exchange, 200, "window.PercyDOM = window.PercyDOM || {};");
            });
            server.start();
        }

        String address() {
            return "http://localhost:" + server.getAddress().getPort();
        }

        void stop() {
            server.stop(0);
        }

        private void healthcheck(HttpExchange exchange) throws IOException {
            healthchecks++;
            String nonce = exchange.getRequestHeaders().getFirst("x-percy-nonce");
            if (nonce != null) {
                nonces.add(nonce);
            }
            if (redirectTo != null) {
                exchange.getResponseHeaders().add("Location", redirectTo + "/percy/healthcheck");
                respond(exchange, 307, "{}");
                return;
            }
            exchange.getResponseHeaders().add("x-percy-core-version", "1.2.3");
            if (nonce != null) {
                for (String value : proof.apply(nonce)) {
                    exchange.getResponseHeaders().add("x-percy-proof", value);
                }
            }
            respond(exchange, status, "{\"type\":\"" + sessionType + "\"}");
        }

        private void receive(HttpExchange exchange, List<String> received) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = exchange.getRequestBody()) {
                byte[] chunk = new byte[1024];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    body.write(chunk, 0, n);
                }
            }
            received.add(new String(body.toByteArray(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"data\":{\"name\":\"received\"}}");
        }

        private void respond(HttpExchange exchange, int code, String text) throws IOException {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }
}
