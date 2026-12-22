package scaffolding;

import io.netty.util.ResourceLeakDetector;
import okhttp3.*;
import okhttp3.internal.concurrent.TaskRunner;
import okhttp3.internal.connection.BufferedSocketKt;
import okhttp3.internal.http2.Header;
import okhttp3.internal.http2.Http2Connection;
import okhttp3.internal.http2.Http2Stream;
import okio.Buffer;
import okio.BufferedSink;
import okio.Okio;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

public class ClientUtils {

    public static final OkHttpClient client;
    public static final X509TrustManager veryTrustingTrustManager = veryTrustingTrustManager();
    private static volatile HttpClient jettyClient;

    static {
        System.setProperty("io.netty.leakDetection.targetRecords", "1000");
        Logger.getLogger(OkHttpClient.class.getName()).setLevel(Level.FINE);
        boolean isDebug = ManagementFactory.getRuntimeMXBean().getInputArguments().toString().contains("jdwp");
        client = new OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
//            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .followRedirects(false)
            .followSslRedirects(false)
            .hostnameVerifier((hostname, session) -> true)
            .readTimeout(isDebug ? 180 : 20, TimeUnit.SECONDS)
            .sslSocketFactory(sslContextForTesting(veryTrustingTrustManager).getSocketFactory(), veryTrustingTrustManager).build();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    }

    public static RequestBody largeRequestBody(StringBuffer sentData) {
        return new RequestBody() {
            public MediaType contentType() {
                return MediaType.parse("text/plain");
            }

            public void writeTo(BufferedSink sink) throws IOException {
                write(sink, "Numbers\n");
                write(sink, "-------\n");
                for (int i = 2; i <= 997; i++) {
                    write(sink, String.format(" * %s\n", i));
                }
            }

            private void write(BufferedSink sink, String s) throws IOException {
                sentData.append(s);
                sink.writeUtf8(s);
            }
        };
    }

    public static Request.Builder request() {
        return new Request.Builder();
    }

    public static Request.Builder request(URI uri) {
        return request().url(uri.toString());
    }

    public static Response call(Request.Builder request) {
        return call(client, request);
    }
    public static Response call(OkHttpClient client, Request.Builder request) {
        Request req = request.build();
        try {
            return client.newCall(req).execute();
        } catch (IOException e) {
            throw new UncheckedIOException("Error while calling " + req, e);
        }
    }

    public static SSLContext sslContextForTesting(TrustManager trustManager) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustManager}, null);
            return context;
        } catch (Exception e) {
            throw new RuntimeException("Cannot set up test SSLContext", e);
        }
    }

    public static X509TrustManager veryTrustingTrustManager() {
        return new X509TrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
            }

            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
            }

            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[]{};
            }
        };
    }

    public static void assertHttp2EchoAcrossEmptyDataFrame(URI uri) throws IOException {
        // Use OkHttp's frame API because a zero-byte RequestBody write can be buffered away.
        try (SSLSocket socket = (SSLSocket) client.sslSocketFactory().createSocket(uri.getHost(), uri.getPort())) {
            socket.setSoTimeout(10000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setApplicationProtocols(new String[]{"h2"});
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            assertThat(socket.getApplicationProtocol(), is("h2"));

            try (Http2Connection connection = new Http2Connection.Builder(true, TaskRunner.INSTANCE)
                .socket(BufferedSocketKt.asBufferedSocket(socket), "mu-server request body test").build()) {
                connection.start();
                Http2Stream stream = connection.newStream(Arrays.asList(
                    new Header(":method", "POST"),
                    new Header(":scheme", "https"),
                    new Header(":authority", uri.getAuthority()),
                    new Header(":path", "/")
                ), true);
                stream.readTimeout().timeout(10, TimeUnit.SECONDS);
                connection.writeData(stream.getId(), false, new Buffer().writeUtf8("Hello"), 5);
                connection.writeData(stream.getId(), false, new Buffer(), 0);
                connection.writeData(stream.getId(), true, new Buffer().writeUtf8("World"), 5);
                connection.flush();

                assertThat(stream.takeHeaders(false).get(":status"), is("200"));
                assertThat(Okio.buffer(stream.getSource()).readUtf8(), is("HelloWorld"));
            }
        }
    }

    public static boolean isHttp2(Response response) {
        return response.protocol().name().equalsIgnoreCase("HTTP_2");
    }

    public static synchronized HttpClient jettyClient() {
        if (jettyClient == null) {
            try {
                SslContextFactory.Client sslContextFactory = new SslContextFactory.Client(true);
                sslContextFactory.setEndpointIdentificationAlgorithm("HTTPS");
                jettyClient = new HttpClient(sslContextFactory);
                jettyClient.start();
            } catch (Exception e) {
                throw new RuntimeException("Couldn't start jetty client", e);
            }
        }
        return jettyClient;
    }

    public static SSLContext getPKCS12Context(String classpathToKeystore, String password) throws Exception {
        try (InputStream keystoreInputStream = ClientUtils.class.getResourceAsStream(classpathToKeystore)) {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(keystoreInputStream, password.toCharArray());
            SSLContext sslContext = SSLContext.getInstance("TLS");
//            String tmfAlgorithm = TrustManagerFactory.getDefaultAlgorithm();
//            TrustManagerFactory tmf = TrustManagerFactory.getInstance(tmfAlgorithm);
//            tmf.init(keyStore);
//            TrustManager[] trustManagers = tmf.getTrustManagers();
            TrustManager[] trustManagers = new TrustManager[] { ClientUtils.veryTrustingTrustManager };


            KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance("PKIX");
            keyManagerFactory.init(keyStore, password.toCharArray());
            sslContext.init(keyManagerFactory.getKeyManagers(), trustManagers, null);
            return sslContext;
        }
    }
}
