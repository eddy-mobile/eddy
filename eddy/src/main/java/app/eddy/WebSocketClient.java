package app.eddy;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A minimal WebSocket client (RFC 6455), text messages only: enough for the relay link, without a library.
 * Reads on one thread; writes are synchronized and may come from any thread.
 */
final class WebSocketClient implements Closeable {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE = 40 * 1024 * 1024;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom random = new SecureRandom();
    private int closeCode = -1;

    private WebSocketClient(Socket socket) throws IOException {
        this.socket = socket;
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    /** Opens ws:// or wss:// (given as http/https URL), with a connect timeout and a read timeout. */
    static WebSocketClient connect(URL url, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        boolean tls = "https".equals(url.getProtocol());
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : tls ? 443 : 80;
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        Socket s = raw;
        if (tls) {
            SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
            ssl.startHandshake();
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                ssl.close();
                throw new IOException("TLS certificate does not match " + host);
            }
            s = ssl;
        }
        s.setSoTimeout(readTimeoutMs);
        WebSocketClient ws = new WebSocketClient(s);
        ws.handshake(url, host, port, tls);
        return ws;
    }

    private void handshake(URL url, String host, int port, boolean tls) throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String path = url.getFile().isEmpty() ? "/" : url.getFile();
        boolean defaultPort = port == (tls ? 443 : 80);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (defaultPort ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                + "User-Agent: Eddy\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String status = readLine();
        if (!status.startsWith("HTTP/1.1 101")) {
            close();
            throw new IOException("WebSocket refused: " + status);
        }
        String accept = null;
        for (String line; !(line = readLine()).isEmpty(); ) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) accept = line.substring(c + 1).trim();
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII));
            if (!Base64.encodeToString(d, Base64.NO_WRAP).equals(accept)) throw new IOException("Bad Sec-WebSocket-Accept");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1) throw new EOFException();
        return b.toString("US-ASCII");
    }

    /** The next text message, or null once the server closed (see {@link #closeCode()}). Answers pings. */
    String read() throws IOException {
        ByteArrayOutputStream msg = null;
        while (true) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) return null;
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0F;
            long len = b1 & 0x7F;
            if (len == 126) len = ((long) readByte() << 8) | readByte();
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            if (len > MAX_MESSAGE) throw new IOException("Message too large: " + len);
            byte[] mask = (b1 & 0x80) != 0 ? readFully(4) : null;
            byte[] payload = readFully((int) len);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            switch (op) {
                case 0x8: // close
                    closeCode = payload.length >= 2 ? ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF) : 1005;
                    try { send(0x8, payload); } catch (IOException ignored) { }
                    return null;
                case 0x9: send(0xA, payload); continue; // ping → pong
                case 0xA: continue;                      // pong
                case 0x1: case 0x2: case 0x0:
                    if (msg == null) msg = new ByteArrayOutputStream();
                    msg.write(payload);
                    if (msg.size() > MAX_MESSAGE) throw new IOException("Message too large");
                    if (fin) return msg.toString("UTF-8");
                    continue;
                default:
                    throw new IOException("Unknown opcode " + op);
            }
        }
    }

    int closeCode() {
        return closeCode;
    }

    void sendText(String text) throws IOException {
        send(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    /** One masked frame (clients must mask). */
    private synchronized void send(int op, byte[] payload) throws IOException {
        ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 14);
        f.write(0x80 | op);
        int len = payload.length;
        if (len < 126) f.write(0x80 | len);
        else if (len < 65536) {
            f.write(0x80 | 126);
            f.write(len >>> 8);
            f.write(len & 0xFF);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) (((long) len >>> (8 * i)) & 0xFF));
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        f.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i % 4]);
        f.write(masked);
        out.write(f.toByteArray());
        out.flush();
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return b;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
