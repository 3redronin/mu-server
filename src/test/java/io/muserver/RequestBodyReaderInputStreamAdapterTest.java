package io.muserver;

import io.netty.buffer.Unpooled;
import jakarta.ws.rs.ClientErrorException;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.internal.concurrent.TaskRunner;
import okhttp3.internal.http2.Header;
import okhttp3.internal.http2.Http2Connection;
import okhttp3.internal.http2.Http2Stream;
import okhttp3.internal.platform.Platform;
import okio.Buffer;
import okio.BufferedSink;
import okio.Okio;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.api.Result;
import org.eclipse.jetty.client.util.InputStreamContentProvider;
import org.junit.After;
import org.junit.Test;
import scaffolding.*;

import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.muserver.MuServerBuilder.httpServer;
import static io.muserver.MuServerBuilder.httpsServer;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static scaffolding.ClientUtils.*;
import static scaffolding.MuAssert.assertEventually;
import static scaffolding.MuAssert.assertNotTimedOut;

public class RequestBodyReaderInputStreamAdapterTest {
    private MuServer server;

    @Test(timeout = 20000)
    public void http2InputStreamReadsAcrossAnEmptyDataFrame() throws Exception {
        server = httpsServer()
            .withHttp2Config(Http2ConfigBuilder.http2Enabled())
            .addHandler(Method.POST, "/", (request, response, pathParams) -> {
                try (InputStream body = request.inputStream().get()) {
                    response.write(new String(Mutils.toByteArray(body, 1024), StandardCharsets.UTF_8));
                }
            })
            .start();

        // Use OkHttp's frame API because a zero-byte RequestBody write can be buffered away.
        URI uri = server.uri();
        try (SSLSocket socket = (SSLSocket) client.sslSocketFactory().createSocket(uri.getHost(), uri.getPort())) {
            socket.setSoTimeout(10000);
            Platform.get().configureTlsExtensions(socket, uri.getHost(), Collections.singletonList(Protocol.HTTP_2));
            socket.startHandshake();
            assertThat(Platform.get().getSelectedProtocol(socket), is("h2"));

            try (Http2Connection connection = new Http2Connection.Builder(true, TaskRunner.INSTANCE).socket(socket).build()) {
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

                assertThat(stream.takeHeaders().get(":status"), is("200"));
                assertThat(Okio.buffer(stream.getSource()).readUtf8(), is("HelloWorld"));
            }
        }
    }

    @Test
    public void emptyIntermediateChunksAreAcknowledgedWithoutEndingTheStream() throws Exception {
        RequestBodyReaderInputStreamAdapter reader = new RequestBodyReaderInputStreamAdapter(100);
        AtomicLong emptyChunksCompleted = new AtomicLong();
        DoneCallback completeEmptyChunk = error -> {
            assertThat(error, is(nullValue()));
            emptyChunksCompleted.incrementAndGet();
        };
        reader.onRequestBodyRead(Unpooled.EMPTY_BUFFER, false, completeEmptyChunk);
        reader.onRequestBodyRead(Unpooled.EMPTY_BUFFER, false, completeEmptyChunk);
        assertThat(emptyChunksCompleted.get(), is(2L));
        assertThat(reader.completed(), is(false));

        reader.onRequestBodyRead(Unpooled.wrappedBuffer(new byte[]{1, 2}), false,
            error -> assertThat(error, is(nullValue())));
        InputStream stream = reader.inputStream();
        assertThat(stream.read(), is(1));
        byte[] bytes = new byte[1];
        assertThat(stream.read(bytes, 0, bytes.length), is(1));
        assertThat(bytes, equalTo(new byte[]{2}));

        reader.onRequestBodyRead(Unpooled.EMPTY_BUFFER, true, completeEmptyChunk);
        assertThat(stream.read(bytes, 0, bytes.length), is(-1));
        assertThat(stream.read(), is(-1));
        assertThat(emptyChunksCompleted.get(), is(3L));
        assertThat(reader.completed(), is(true));
    }

    @Test
    public void readsRemainInterruptibleAfterAnEmptyIntermediateChunk() throws Exception {
        for (boolean bulk : new boolean[]{false, true}) {
            RequestBodyReaderInputStreamAdapter reader = new RequestBodyReaderInputStreamAdapter(100);
            reader.onRequestBodyRead(Unpooled.EMPTY_BUFFER, false, error -> assertThat(error, nullValue()));
            InputStream stream = reader.inputStream();
            FutureTask<Integer> read = new FutureTask<>(() -> bulk ? stream.read(new byte[1], 0, 1) : stream.read());
            Thread thread = new Thread(read);
            thread.setDaemon(true);
            thread.start();
            try {
                assertEventually(thread::getState, is(Thread.State.WAITING));
            } finally {
                thread.interrupt();
            }
            ExecutionException failure = assertThrows(ExecutionException.class,
                () -> read.get(5, TimeUnit.SECONDS));
            assertThat(failure.getCause(), instanceOf(InterruptedIOException.class));
        }
    }

    @Test
    public void largeBodiesCanBeStreamed() throws IOException {
        int chunkSize = 10000;
        int loops = 640; // want this to be larger, but GitHub Actions runs this too slow

        server = ServerUtils.httpsServerForTest()
            .withMaxRequestSize(loops * (long) chunkSize)
            .addHandler((request, response) -> {
                response.contentType("application/octet-stream");
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"))) {
                    byte[] buffer = new byte[chunkSize];
                    int read;
                    long received = 0;
                    while ((read = is.read(buffer)) > -1) {
                        received += read;
                    }
                    response.write("Got " + received + " bytes");
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new RequestBody() {
                @Override
                public MediaType contentType() {
                    return MediaType.get("application/octet-stream");
                }

                @Override
                public void writeTo(BufferedSink bufferedSink) throws IOException {
                    byte[] ones = new byte[chunkSize];
                    Arrays.fill(ones, (byte) 1);
                    for (int i = 0; i < loops; i++) {
                        ByteBuffer src = ByteBuffer.wrap(ones);
                        bufferedSink.write(src);
                    }
                }
            });

        try (Response resp = call(request)) {
            assertThat(resp.code(), is(200));
            assertThat(resp.body().string(), equalTo("Got " + ((long) chunkSize * (long) loops) + " bytes"));
        }
    }

    @Test(timeout = 30000)
    public void hugeBodiesCanBeStreamedWithJetty() throws Exception {

        long loops = 1000;
        int chunkSize = 64000;

        server = ServerUtils.httpsServerForTest()
            .withMaxRequestSize(loops * (long) chunkSize)
            .addHandler((request, response) -> {
                response.contentType("application/octet-stream");
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"));
                     OutputStream out = response.outputStream(chunkSize)) {
                    Mutils.copy(is, out, chunkSize);
                }
                return true;
            })
            .start();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Result> clientResult = new AtomicReference<>();
        AtomicLong bytesReceived = new AtomicLong();

        try (PipedOutputStream uploadOutStream = new PipedOutputStream();
             InputStreamContentProvider inputProvider = new InputStreamContentProvider(new PipedInputStream(uploadOutStream, chunkSize), chunkSize)) {

            jettyClient().newRequest(server.uri())
                .method("POST")
                .header("content-type", "application/octet-stream")
                .content(inputProvider)
                .send(new org.eclipse.jetty.client.api.Response.Listener() {
                    @Override
                    public void onBegin(org.eclipse.jetty.client.api.Response response) {
                    }

                    @Override
                    public void onContent(org.eclipse.jetty.client.api.Response response, ByteBuffer content) {
                        bytesReceived.addAndGet(content.remaining());
                    }

                    @Override
                    public void onComplete(Result result) {
                        clientResult.set(result);
                        latch.countDown();
                    }
                });


            byte[] ones = new byte[chunkSize];
            Arrays.fill(ones, (byte) 1);
            for (int i = 0; i < loops; i++) {
                uploadOutStream.write(ones);
                uploadOutStream.flush();
            }
            uploadOutStream.close();
            assertNotTimedOut("Response complete", latch);
            assertThat(bytesReceived.get(), equalTo(loops * (long) chunkSize));
            assertThat(clientResult.get().getFailure(), nullValue());
            assertThat(clientResult.get().getResponse().getStatus(), is(200));
        }
    }

    @Test
    public void requestBodiesCanBeReadAsInputStreams() throws IOException {
        server = ServerUtils.httpsServerForTest()
            .addHandler((request, response) -> {
                Optional<InputStream> inputStream = request.inputStream();
                try (OutputStream os = response.outputStream();
                     InputStream is = inputStream.orElseThrow(() -> new MuException("No input stream"))) {
                    Mutils.copy(is, os, 8192);
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(10, 10));

        try (Response resp = call(request)) {
            assertThat(resp.code(), equalTo(200));
            assertThat(resp.body().string(), equalTo("Loop 0\nLoop 1\nLoop 2\nLoop 3\nLoop 4\nLoop 5\nLoop 6\nLoop 7\nLoop 8\nLoop 9\n"));
        }
    }

    @Test
    public void chunkedRequestBodiesCanBeRead() throws Exception {
        server = httpServer()
            .addHandler((request, response) -> {
                try (InputStreamReader isr = new InputStreamReader(request.inputStream().get())) {
                    char[] buffer = new char[100];
                    int read;
                    StringBuilder sb = new StringBuilder();
                    while ((read = isr.read(buffer)) != -1) {
                        sb.append(buffer, 0, read);
                    }
                    response.write(sb.toString());
                }
                return true;
            })
            .start();

        try (Http1Client client = Http1Client.connect(server.uri())) {
            client.writeRequestLine(Method.POST, "/")
                .writeHeader("content-type", "text/plain")
                .writeHeader("transfer-encoding", "chunked")
                .endHeaders()
                .writeAscii("5\r\nHello\r\n")
                .writeAscii("1\r\n \r\n")
                .writeAscii("5\r\nWorld\r\n")
                .writeAscii("0\r\n\r\n")
                .flush();
            client.readLine();
            Headers headers = client.readHeaders();
            String body = client.readBody(headers);
            assertThat(body, equalTo("Hello World"));
        }


    }


    @Test
    public void canReadByteByByte() throws IOException {
        server = ServerUtils.httpsServerForTest()
            .addHandler((request, response) -> {
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"))) {
                    int val;
                    while ((val = is.read()) > -1) {
                        response.sendChunk("" + ((char) val));
                    }
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(10, 10));

        try (Response resp = call(request)) {
            assertThat(resp.code(), equalTo(200));
            assertThat(resp.body().string(), equalTo("Loop 0\nLoop 1\nLoop 2\nLoop 3\nLoop 4\nLoop 5\nLoop 6\nLoop 7\nLoop 8\nLoop 9\n"));
        }
    }

    @Test
    public void closingTheStreamEarlyIsFine() throws Exception {
        byte[] chunkPayload = StringUtils.randomBytes(2);
        server = ServerUtils.httpsServerForTest()
            .addHandler((request, response) -> {
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"))) {
                    response.sendChunk("The first letter is " + ((char) is.read()));
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(10));

        try (Response resp = call(request.post(new RequestBody() {
            public MediaType contentType() {
                return MediaType.parse("text/plain");
            }

            public void writeTo(BufferedSink bufferedSink) throws IOException {
                bufferedSink.write(chunkPayload);
                bufferedSink.flush();
                bufferedSink.write(chunkPayload);
                bufferedSink.flush();
            }
        }))) {
            assertThat(resp.body().string(), equalTo("The first letter is " + ((char)chunkPayload[0])));
            assertThat(resp.code(), equalTo(200)); // server error or closed connection is fine
        }
    }

    @Test
    public void skipAndAvailableWork() throws IOException {
        server = ServerUtils.httpsServerForTest()
            .addHandler((request, response) -> {
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"))) {
                    response.sendChunk("read " + ((char) is.read()) + " / available " + is.available() + " / skip " + is.skip(6) + " / available " + is.available() + " / read " + ((char) is.read()) + " / available " + is.available() + "\n");
                    while (is.read() > -1) {
                    }
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(10));

        String msg1 = "Hello from message one";
        try (Response resp = call(request.post(new RequestBody() {
            public MediaType contentType() {
                return MediaType.parse("text/plain");
            }

            public void writeTo(BufferedSink bufferedSink) throws IOException {
                bufferedSink.write(msg1.getBytes(StandardCharsets.US_ASCII));
                bufferedSink.flush();
            }
        }))) {
            assertThat(resp.body().string(), equalTo("read " + msg1.charAt(0) + " / available "
                + (msg1.length() - 1) + " / skip 6 / available " + (msg1.length() - 7) + " / read " + msg1.charAt(7) + " / available " + (msg1.length() - 8) + "\n"));
        }
    }

    @Test
    public void readingAfterFinishedThrows() throws IOException {
        server = ServerUtils.httpsServerForTest()
            .addHandler((request, response) -> {
                try (InputStream is = request.inputStream().orElseThrow(() -> new MuException("No input stream"))) {
                    while (is.read() > -1) {
                    }
                    response.write("After it was already closed it returned " + is.read());
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(10, 2));

        try (Response resp = call(request)) {
            assertThat(resp.body().string(), equalTo("After it was already closed it returned -1"));
        }
    }

    @Test
    public void exceedingUploadSizeResultsIn413OrKilledConnectionForChunkedRequestWhereResponseNotStarted() throws Exception {
        AtomicReference<Throwable> exception = new AtomicReference<>();
        server = ServerUtils.httpsServerForTest()
            .withMaxRequestSize(1000)
            .addHandler((request, response) -> {
                if (request.inputStream().isPresent()) {
                    try (InputStream is = request.inputStream().get()) {
                        while (is.read() > -1) {
                        }
                    } catch (Throwable e) {
                        exception.set(e);
                        throw e;
                    }
                }
                return true;
            })
            .start();

        Request.Builder request = request()
            .url(server.uri().toString())
            .post(new SlowBodySender(1000, 0));

        try (Response resp = call(request)) {
            assertThat(resp.code(), equalTo(413));
            assertThat(resp.body().string(), containsString("413 Request Entity Too Large"));
        } catch (Exception e) {
            // The HttpServerKeepAliveHandler will probably close the connection before the full request body is read, which is probably a good thing in this case.
            // So allow a valid 413 response or an error
            MuAssert.assertIOException(e);
        }
        assertEventually(exception::get, instanceOf(ClientErrorException.class));
        assertThat(((ClientErrorException) exception.get()).getResponse().getStatus(), equalTo(413));
    }

    @After
    public void destroy() throws Exception {
        MuAssert.stopAndCheck(server);
    }

}