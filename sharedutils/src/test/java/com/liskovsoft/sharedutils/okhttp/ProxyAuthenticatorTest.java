package com.liskovsoft.sharedutils.okhttp;

import androidx.annotation.Nullable;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The login of the app's HTTP proxy (see ProxyAuthenticator): OkHttp asked no one for it, and a proxy that wants one answered every
 * request with HTTP 407
 */
@RunWith(RobolectricTestRunner.class)
public class ProxyAuthenticatorTest {
    private static final String USER = "user";
    private static final String PASSWORD = "secret";
    private static final String LOGIN = Credentials.basic(USER, PASSWORD);
    private static final String[] PROPERTIES = {"http.proxyUser", "http.proxyPassword", "https.proxyUser", "https.proxyPassword"};

    @After
    public void clearLogin() {
        for (String property : PROPERTIES) {
            System.clearProperty(property);
        }
    }

    @Test
    public void anHttpRequestIsSentAgainWithTheLogin() throws IOException {
        setLogin("http", USER, PASSWORD);

        try (FakeProxy proxy = new FakeProxy(LOGIN);
             Response response = newClient(proxy).newCall(new Request.Builder().url("http://example.test/").build()).execute()) {
            assertEquals(200, response.code());
            assertEquals("ok", response.body().string());
            // Asked for it by the proxy's 407
            assertEquals(Arrays.asList("", LOGIN), proxy.getLogins());
        }
    }

    /**
     * Sent again, it would be refused again, till OkHttp gave up after 20 tries ("Too many follow-up requests")
     */
    @Test
    public void aLoginTheProxyRefusesIsSentOnce() throws IOException {
        setLogin("http", USER, "wrong");

        try (FakeProxy proxy = new FakeProxy(LOGIN);
             Response response = newClient(proxy).newCall(new Request.Builder().url("http://example.test/").build()).execute()) {
            assertEquals(407, response.code());
            assertEquals(Arrays.asList("", Credentials.basic(USER, "wrong")), proxy.getLogins());
        }
    }

    /**
     * The tunnel's CONNECT carries it from the start (OkHttp's own challenge before it, see ProxyAuthenticator#authenticate). Refused,
     * the request fails at once with OkHttp's words (the app adds the request's host, see RetrofitHelper#getResponse), rather than
     * after 21 tunnels ("Too many tunnel connections attempted").
     */
    @Test
    public void anHttpsTunnelCarriesTheLoginAndARefusalFailsIt() throws IOException {
        setLogin("https", USER, PASSWORD);

        try (FakeProxy proxy = new FakeProxy(null)) {
            try {
                newClient(proxy).newCall(new Request.Builder().url("https://example.test/").build()).execute().close();
                fail("A tunnel the proxy refused was taken for an answer");
            } catch (IOException e) {
                assertTrue(String.valueOf(e), String.valueOf(e.getMessage()).contains("Failed to authenticate with proxy"));
            }

            assertEquals(Collections.singletonList("CONNECT example.test:443 HTTP/1.1"), proxy.getRequestLines());
            assertEquals(Collections.singletonList(LOGIN), proxy.getLogins());
        }
    }

    @Test
    public void noLoginSetAnswersNothing() {
        assertNull(ProxyAuthenticator.INSTANCE.authenticate(null, challenge("http://example.test/", "GET", "Basic realm=\"test\"")));
        assertNull(ProxyAuthenticator.INSTANCE.authenticate(null, challenge("https://example.test/", "CONNECT", "OkHttp-Preemptive")));
    }

    /**
     * As the JDK's ProxySelector picks the proxy: http.* for an HTTP request, https.* for an HTTPS one
     */
    @Test
    public void theLoginIsTheOneOfTheRequestsScheme() {
        setLogin("https", USER, PASSWORD);

        assertNull(ProxyAuthenticator.INSTANCE.authenticate(null, challenge("http://example.test/", "GET", "Basic realm=\"test\"")));

        Request request = ProxyAuthenticator.INSTANCE.authenticate(null,
                challenge("https://example.test/", "CONNECT", "OkHttp-Preemptive"));

        assertEquals(LOGIN, request != null ? request.header("Proxy-Authorization") : null);
    }

    /**
     * Each client the app's requests go through a proxy with
     */
    @Test
    public void theAppsClientsLogIn() {
        assertSame(ProxyAuthenticator.INSTANCE, OkHttpCommons.setupBuilder(new OkHttpClient.Builder()).build().proxyAuthenticator());
        assertSame(ProxyAuthenticator.INSTANCE, OkHttpDohResolver.getBaseClient().proxyAuthenticator());
    }

    private static void setLogin(String scheme, String user, String password) {
        System.setProperty(scheme + ".proxyUser", user);
        System.setProperty(scheme + ".proxyPassword", password);
    }

    private static OkHttpClient newClient(FakeProxy proxy) {
        return new OkHttpClient.Builder()
                .proxy(proxy.getProxy())
                .proxyAuthenticator(ProxyAuthenticator.INSTANCE)
                // A failed tunnel isn't tried again on another connection: each request the proxy got is counted
                .retryOnConnectionFailure(false)
                .callTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    private static Response challenge(String url, String method, String scheme) {
        return new Response.Builder()
                .request(new Request.Builder().url(url).method(method, null).build())
                .protocol(Protocol.HTTP_1_1)
                .code(407)
                .message("Proxy Authentication Required")
                .header("Proxy-Authenticate", scheme)
                .build();
    }

    /**
     * An HTTP proxy that wants a login: 407 for any other, "ok" for an HTTP request with it. A connection a request.
     */
    private static final class FakeProxy implements Closeable {
        private final ServerSocket mServer;
        @Nullable
        private final String mLogin;
        private final List<String> mRequestLines = Collections.synchronizedList(new ArrayList<>());
        private final List<String> mLogins = Collections.synchronizedList(new ArrayList<>());

        /**
         * @param login the Proxy-Authorization it takes, null for none
         */
        FakeProxy(@Nullable String login) throws IOException {
            mLogin = login;
            mServer = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread thread = new Thread(this::serve, "FakeProxy");
            thread.setDaemon(true);
            thread.start();
        }

        Proxy getProxy() {
            return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(InetAddress.getLoopbackAddress(), mServer.getLocalPort()));
        }

        List<String> getRequestLines() {
            synchronized (mRequestLines) {
                return new ArrayList<>(mRequestLines);
            }
        }

        /**
         * Each request's Proxy-Authorization, empty for none
         */
        List<String> getLogins() {
            synchronized (mLogins) {
                return new ArrayList<>(mLogins);
            }
        }

        private void serve() {
            while (!mServer.isClosed()) {
                try (Socket socket = mServer.accept()) {
                    socket.setSoTimeout(5_000);
                    answer(socket);
                } catch (IOException e) {
                    // Closed at the test's end
                }
            }
        }

        private void answer(Socket socket) throws IOException {
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();

            if (requestLine == null) {
                return;
            }

            String login = "";

            for (String line = reader.readLine(); line != null && !line.isEmpty(); line = reader.readLine()) {
                int colon = line.indexOf(':');

                if (colon > 0 && "Proxy-Authorization".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    login = line.substring(colon + 1).trim();
                }
            }

            // Before it answers: the client may read the answer and go on before the test reads these
            mRequestLines.add(requestLine);
            mLogins.add(login);

            String answer = login.equals(mLogin) && !requestLine.startsWith("CONNECT ")
                    ? "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    : "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(answer.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            mServer.close();
        }
    }
}
