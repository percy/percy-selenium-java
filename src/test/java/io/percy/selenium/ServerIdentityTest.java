package io.percy.selenium;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.remote.RemoteWebDriver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The SDK must only trust a server that proves it holds the per-run token issued by
 * {@code percy exec}. Contract: the SDK sends {@code x-percy-nonce} on
 * {@code GET /percy/healthcheck}; the CLI answers with {@code x-percy-proof}, the
 * lowercase hex HMAC-SHA256 of that nonce keyed with the token. The SDK also sends a
 * fresh nonce on {@code GET /percy/dom.js}; the CLI signs the label {@code percy-dom-js},
 * the nonce and the script body together, so the script that runs in the page is bound to
 * the server that holds the token.
 */
public class ServerIdentityTest {

    private static final String TOKEN = "test-run-token-0123456789abcdefghij";
    private static final String UNVERIFIED_WARNING = "identity of the Percy server";

    private final List<HttpServer> servers = new ArrayList<>();
    private String originalAddress;
    private String originalToken;
    private boolean originalStrict;

    @BeforeEach
    public void saveSettings() throws Exception {
        originalAddress = (String) getStatic("PERCY_SERVER_ADDRESS");
    }

    @AfterEach
    public void restoreSettings() throws Exception {
        setStatic("PERCY_SERVER_ADDRESS", originalAddress);
        if (originalToken != null) {
            setStatic("PERCY_SERVER_TOKEN", originalToken);
            setStatic("PERCY_REQUIRE_SERVER_IDENTITY", originalStrict);
        }
        for (HttpServer server : servers) {
            server.stop(0);
        }
    }

    @Test
    public void healthcheckRejectsSquatterWithoutRunTokenProof() throws Exception {
        configure(TOKEN, false);
        FakeServer squatter = startServer(nonce -> null);

        assertRejected(squatter);
    }

    @Test
    public void healthcheckAcceptsServerWithValidRunTokenProof() throws Exception {
        configure(TOKEN, false);
        FakeServer cli = startServer(nonce -> hmacHex(TOKEN, nonce));

        Percy percy = new Percy(mock(RemoteWebDriver.class));

        assertTrue(isEnabled(percy));
        assertEquals("window.PercyDOM = {};", fetchDom(percy));
        assertEquals(1, cli.nonces.size());
        assertTrue(cli.nonces.get(0).matches("[0-9a-f]{32}"), cli.nonces.get(0));
    }

    @Test
    public void healthcheckSendsAFreshNonceEveryTime() throws Exception {
        configure(TOKEN, false);
        FakeServer cli = startServer(nonce -> hmacHex(TOKEN, nonce));

        new Percy(mock(RemoteWebDriver.class));
        new Percy(mock(RemoteWebDriver.class));

        assertEquals(2, cli.nonces.size());
        assertNotEquals(cli.nonces.get(0), cli.nonces.get(1));
    }

    @Test
    public void healthcheckWithoutRunTokenWarnsAndStaysEnabled() throws Exception {
        configure("", false);
        startServer(nonce -> null);
        Field warned = Percy.class.getDeclaredField("identityUnverifiedWarned");
        warned.setAccessible(true);
        ((AtomicBoolean) warned.get(null)).set(false);

        PrintStream originalOut = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buffer, true));
            assertTrue(isEnabled(new Percy(mock(RemoteWebDriver.class))));
            assertTrue(isEnabled(new Percy(mock(RemoteWebDriver.class))));
        } finally {
            System.setOut(originalOut);
        }

        String out = buffer.toString();
        assertEquals(1, out.split(Pattern.quote(UNVERIFIED_WARNING), -1).length - 1, out);
    }

    @Test
    public void healthcheckRejectsWrongProof() throws Exception {
        configure(TOKEN, false);
        assertRejected(startServer(nonce -> hmacHex("another-token-0123456789abcdefghij", nonce)));
    }

    @Test
    public void healthcheckRejectsEchoedNonce() throws Exception {
        configure(TOKEN, false);
        assertRejected(startServer(nonce -> nonce));
    }

    @Test
    public void healthcheckRejectsRawTokenAsProof() throws Exception {
        configure(TOKEN, false);
        assertRejected(startServer(nonce -> TOKEN));
    }

    @Test
    public void healthcheckRejectsUpperCaseProof() throws Exception {
        configure(TOKEN, false);
        assertRejected(startServer(nonce -> hmacHex(TOKEN, nonce).toUpperCase()));
    }

    @Test
    public void healthcheckRejectsBase64Proof() throws Exception {
        configure(TOKEN, false);
        assertRejected(startServer(nonce -> Base64.getEncoder().encodeToString(hmac(TOKEN, nonce))));
    }

    // HTTP strips spaces and tabs around a header value before the SDK sees it, so
    // the "no trimming" rule is asserted on the comparison itself.
    @Test
    public void proofComparisonDoesNotTrimWhitespace() throws Exception {
        String nonce = "000102030405060708090a0b0c0d0e0f";
        String proof = hmacHex(TOKEN, nonce);
        Method method = Percy.class.getDeclaredMethod("proofMatches", String.class, String.class, String.class);
        method.setAccessible(true);

        assertTrue((boolean) method.invoke(null, TOKEN, nonce, proof));
        assertFalse((boolean) method.invoke(null, TOKEN, nonce, " " + proof));
        assertFalse((boolean) method.invoke(null, TOKEN, nonce, proof + "\n"));
    }

    @Test
    public void healthcheckRejectsReplayedProof() throws Exception {
        configure(TOKEN, false);
        final List<String> firstProof = new CopyOnWriteArrayList<>();
        startServer(nonce -> {
            if (firstProof.isEmpty()) {
                firstProof.add(hmacHex(TOKEN, nonce));
            }
            return firstProof.get(0);
        });

        assertTrue(isEnabled(new Percy(mock(RemoteWebDriver.class))));
        assertFalse(isEnabled(new Percy(mock(RemoteWebDriver.class))));
    }

    @Test
    public void emptyOrWhitespaceTokenCountsAsNoToken() throws Exception {
        for (String token : new String[] { "", "   ", "\t\n" }) {
            configure(token, true);
            FakeServer server = startServer(nonce -> hmacHex("", nonce));

            assertRejected(server);
            assertTrue(server.nonces.isEmpty());
        }
    }

    @Test
    public void strictModeWithoutRunTokenDisablesPercy() throws Exception {
        configure("", true);
        assertRejected(startServer(nonce -> null));
    }

    @Test
    public void healthcheckRedirectToAnotherPortIsNotFollowed() throws Exception {
        configure(TOKEN, false);
        FakeServer other = startServer(nonce -> hmacHex(TOKEN, nonce));
        FakeServer squatter = startServer(nonce -> null);
        squatter.healthcheckRedirect = other.address + "/percy/healthcheck";
        setStatic("PERCY_SERVER_ADDRESS", squatter.address);

        assertRejected(squatter);
        assertTrue(other.nonces.isEmpty());
    }

    @Test
    public void domJsRedirectToAnotherPortIsNotFollowed() throws Exception {
        configure(TOKEN, false);
        FakeServer other = startServer(nonce -> null);
        FakeServer cli = startServer(nonce -> hmacHex(TOKEN, nonce));
        cli.domRedirect = other.address + "/percy/dom.js";

        Percy percy = new Percy(mock(RemoteWebDriver.class));
        assertTrue(isEnabled(percy));

        assertEquals("", fetchDom(percy));
        assertFalse(isEnabled(percy));
        assertTrue(other.requests.isEmpty(), other.requests.toString());
    }

    @Test
    public void domJsIsNotFetchedWithoutVerifiedIdentity() throws Exception {
        configure(TOKEN, false);
        FakeServer squatter = startServer(nonce -> null);
        Percy percy = new Percy(mock(RemoteWebDriver.class));
        Field enabled = Percy.class.getDeclaredField("isPercyEnabled");
        enabled.setAccessible(true);
        enabled.set(percy, true);

        assertEquals("", fetchDom(percy));
        assertFalse(isEnabled(percy));
        assertFalse(squatter.requests.contains("/percy/dom.js"), squatter.requests.toString());
    }

    @Test
    public void domJsIsFetchedWithAFreshNonceAndVerifiedBeforeCaching() throws Exception {
        configure(TOKEN, false);
        FakeServer cli = startServer(nonce -> hmacHex(TOKEN, nonce));
        Percy percy = new Percy(mock(RemoteWebDriver.class));

        assertEquals("window.PercyDOM = {};", fetchDom(percy));
        assertEquals(1, cli.domNonces.size());
        assertTrue(cli.domNonces.get(0).matches("[0-9a-f]{32}"), cli.domNonces.get(0));
        assertNotEquals(cli.nonces.get(0), cli.domNonces.get(0));

        // the verified script is cached, so later captures do not fetch it again
        assertEquals("window.PercyDOM = {};", fetchDom(percy));
        assertEquals(1, cli.domNonces.size());
    }

    @Test
    public void domJsWithoutProofIsNotUsed() throws Exception {
        assertDomJsRejected((nonce, body) -> null);
    }

    @Test
    public void domJsSignedWithTheHealthcheckProofIsNotUsed() throws Exception {
        assertDomJsRejected((nonce, body) -> hmacHex(TOKEN, nonce));
    }

    @Test
    public void domJsSignedForAnotherScriptIsNotUsed() throws Exception {
        assertDomJsRejected((nonce, body) -> hmacHex(TOKEN, domMessage(nonce, "window.PercyDOM = null;")));
    }

    @Test
    public void domJsSignedWithAnotherTokenIsNotUsed() throws Exception {
        assertDomJsRejected((nonce, body) -> hmacHex("another-token-0123456789abcdefghij", domMessage(nonce, body)));
    }

    @Test
    public void domJsIsFetchedWithoutNonceWhenThereIsNoToken() throws Exception {
        configure("", false);
        FakeServer server = startServer(nonce -> null);
        server.domSigner = null;
        Percy percy = new Percy(mock(RemoteWebDriver.class));

        assertEquals("window.PercyDOM = {};", fetchDom(percy));
        assertTrue(isEnabled(percy));
        assertTrue(server.domNonces.isEmpty());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** A failed check must stop the dom.js fetch, any script execution and the snapshot post. */
    private void assertRejected(FakeServer server) throws Exception {
        RemoteWebDriver driver = mock(RemoteWebDriver.class);
        Percy percy = new Percy(driver);

        assertFalse(isEnabled(percy));
        assertNull(percy.snapshot("rejected"));
        assertFalse(server.requests.contains("/percy/dom.js"), server.requests.toString());
        assertFalse(server.requests.contains("/percy/snapshot"), server.requests.toString());
        assertTrue(mockingDetails(driver).getInvocations().stream()
            .noneMatch(invocation -> invocation.getMethod().getName().startsWith("execute")));
    }

    /** The healthcheck proves the token, but the dom.js response is not signed correctly. */
    private void assertDomJsRejected(DomSigner signer) throws Exception {
        configure(TOKEN, false);
        FakeServer cli = startServer(nonce -> hmacHex(TOKEN, nonce));
        cli.domSigner = signer;
        Percy percy = new Percy(mock(RemoteWebDriver.class));
        assertTrue(isEnabled(percy));

        assertEquals("", fetchDom(percy));
        assertFalse(isEnabled(percy));
        assertEquals("", getField(percy, "domJs"));
    }

    private static Object getField(Percy percy, String name) throws Exception {
        Field field = Percy.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(percy);
    }

    private void configure(String token, boolean strict) throws Exception {
        if (originalToken == null) {
            originalToken = (String) getStatic("PERCY_SERVER_TOKEN");
            originalStrict = (boolean) getStatic("PERCY_REQUIRE_SERVER_IDENTITY");
        }
        setStatic("PERCY_SERVER_TOKEN", token);
        setStatic("PERCY_REQUIRE_SERVER_IDENTITY", strict);
    }

    /** Starts a fake server and points the SDK at it. */
    private FakeServer startServer(Function<String, String> prover) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        FakeServer fake = new FakeServer("http://localhost:" + server.getAddress().getPort(), prover);
        server.createContext("/", fake::handle);
        server.start();
        servers.add(server);
        setStatic("PERCY_SERVER_ADDRESS", fake.address);
        return fake;
    }

    private static final class FakeServer {
        final String address;
        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<String> nonces = new CopyOnWriteArrayList<>();
        private final Function<String, String> prover;
        final List<String> domNonces = new CopyOnWriteArrayList<>();
        String healthcheckRedirect;
        String domRedirect;
        // Signs dom.js responses for a nonce; null sends no proof.
        DomSigner domSigner = (nonce, body) -> hmacHex(TOKEN, domMessage(nonce, body));

        FakeServer(String address, Function<String, String> prover) {
            this.address = address;
            this.prover = prover;
        }

        void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            // The SDK's own log calls are not interesting here.
            if (!"/percy/log".equals(path)) {
                requests.add(path);
            }

            String redirect = "/percy/healthcheck".equals(path) ? healthcheckRedirect
                : "/percy/dom.js".equals(path) ? domRedirect : null;
            if (redirect != null) {
                exchange.getResponseHeaders().add("Location", redirect);
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }

            String body = "{}";
            if ("/percy/healthcheck".equals(path)) {
                exchange.getResponseHeaders().add("x-percy-core-version", "1.0.0");
                String nonce = exchange.getRequestHeaders().getFirst("x-percy-nonce");
                if (nonce != null) {
                    nonces.add(nonce);
                }
                String proof = prover.apply(nonce == null ? "" : nonce);
                if (proof != null) {
                    exchange.getResponseHeaders().add("x-percy-proof", proof);
                }
            } else if ("/percy/dom.js".equals(path)) {
                body = "window.PercyDOM = {};";
                String nonce = exchange.getRequestHeaders().getFirst("x-percy-nonce");
                if (nonce != null) {
                    domNonces.add(nonce);
                    String proof = domSigner == null ? null : domSigner.sign(nonce, body);
                    if (proof != null) {
                        exchange.getResponseHeaders().add("x-percy-proof", proof);
                    }
                }
            }

            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        }
    }

    private interface DomSigner {
        String sign(String nonce, String body);
    }

    /** The message the CLI signs for dom.js: label, newline, nonce, newline, body. */
    private static String domMessage(String nonce, String body) {
        return "percy-dom-js\n" + nonce + "\n" + body;
    }

    private static byte[] hmac(String token, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            // SecretKeySpec rejects an empty key; a single zero byte is the same HMAC key.
            byte[] key = token.isEmpty() ? new byte[1] : token.getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(nonce.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hmacHex(String token, String nonce) {
        StringBuilder hex = new StringBuilder();
        for (byte b : hmac(token, nonce)) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return hex.toString();
    }

    private static boolean isEnabled(Percy percy) throws Exception {
        Field field = Percy.class.getDeclaredField("isPercyEnabled");
        field.setAccessible(true);
        return (boolean) field.get(percy);
    }

    private static String fetchDom(Percy percy) throws Exception {
        Method method = Percy.class.getDeclaredMethod("fetchPercyDOM");
        method.setAccessible(true);
        return (String) method.invoke(percy);
    }

    private static Object getStatic(String name) throws Exception {
        Field field = Percy.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setStatic(String name, Object value) throws Exception {
        Field field = Percy.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
