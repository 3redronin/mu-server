package io.muserver;

import io.netty.buffer.ByteBuf;
import jakarta.ws.rs.WebApplicationException;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

class RequestBodyReaderInputStreamAdapter extends RequestBodyReader {
    private boolean receivedLast = false;
    private boolean finished = false;
    private ByteBuf currentBuf;
    private DoneCallback currentCallback;
    private boolean userClosed = false;
    private final Object lock = new Object();

    private final InputStream stream = new InputStream() {
        @Override
        public int read() throws IOException {

            synchronized (lock) {
                if (finished) {
                    return -1;
                }
                ByteBuf buffer = waitForData();
                if (buffer.readableBytes() == 0) {
                    afterConsumed();
                    return -1;
                }
                byte b = buffer.readByte();
                afterConsumed();
                return b;
            }
        }

        @Override
        public int read(byte[] b) throws IOException {
            return read(b, 0, b.length);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            } else if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException();
            } else if (len == 0) {
                return 0;
            }

            synchronized (lock) {
                if (userClosed) {
                    throw new IOException("Cannot call read after the stream is closed");
                }
                if (finished) {
                    return -1;
                }
                ByteBuf buffer = waitForData();
                if (buffer.readableBytes() == 0) {
                    afterConsumed();
                    return -1;
                }
                int actual = Math.min(len, buffer.readableBytes());
                buffer.readBytes(b, off, actual);
                afterConsumed();
                return actual;
            }
        }

        @Override
        public long skip(long n) throws IOException {
            synchronized (lock) {
                ByteBuf buffer = waitForData();
                int toSkip = Math.min((int) n, buffer.readableBytes());
                buffer.skipBytes(toSkip);
                afterConsumed();
                return toSkip;
            }
        }

        @Override
        public int available() {
            synchronized (lock) {
                return currentBuf == null ? 0 : currentBuf.readableBytes();
            }
        }

        @Override
        public void close() throws IOException {
            synchronized (lock) {
                if (!userClosed) {
                    userClosed = true;
                    if (currentCallback != null) {
                        // just discard it
                        try {
                            currentCallback.onComplete(null);
                        } catch (Exception e2) {
                            throw new IOException("Exception raising error", e2);
                        }
                        currentBuf = null;
                    }
                }
            }
        }

    };

    private void throwIfErrored() throws IOException {
        Throwable cur = currentError();
        if (cur instanceof WebApplicationException) {
            throw (WebApplicationException)cur;
        }
        if (cur != null) {
            throw new IOException("Error while reading request body", cur);
        }
    }

    @Override
    public void cleanup() {
        if (currentCallback != null) {
            try {
                currentCallback.onComplete(new MuException("Request did not complete"));
            } catch (Exception ignored) {
            }
            currentCallback = null;
        }
    }

    RequestBodyReaderInputStreamAdapter(long maxSize) {
        super(maxSize);
    }

    public InputStream inputStream() {
        return stream;
    }

    @Override
    void onCancelled(Throwable cause) {
        super.onCancelled(cause);
        synchronized (lock) {
            lock.notify();
        }
    }

    @Override
    public void onRequestBodyRead0(ByteBuf content, boolean last, DoneCallback callback) {
        synchronized (lock) {

            // An empty intermediate chunk has nothing for the stream to consume.
            if (userClosed || (!last && !content.isReadable())) {
                try {
                    callback.onComplete(null);
                } catch (Exception ignored) {
                }
                return;
            }
            if (currentBuf != null) {
                throw new IllegalStateException("Got content before the previous was completed");
            }
            if (currentCallback != null) {
                throw new IllegalStateException("Got content before the previous callback was invoked");
            }
            this.currentBuf = content;
            this.currentCallback = callback;
            if (last) {
                receivedLast = true;
            }
            lock.notify();
        }
    }


    private void afterConsumed() throws IOException {
        if (currentBuf.readableBytes() == 0) {
            currentBuf = null;
            try {
                currentCallback.onComplete(null);
                currentCallback = null;
            } catch (Exception e) {
                throw new IOException("Error completing done callback", e);
            } finally {
                if (receivedLast) {
                    finished = true;
                }
            }
        }
    }

    private ByteBuf waitForData() throws IOException {

        throwIfErrored();
        try {
            while (currentBuf == null) {
                lock.wait();
                throwIfErrored();
            }
            return currentBuf;
        } catch (InterruptedException e) {
            DoneCallback cb = this.currentCallback;
            if (cb != null) {
                try {
                    cb.onComplete(e);
                } catch (Exception ignored) { }
            }
            throw new InterruptedIOException("Timed out waiting for data");
        }
    }

}
