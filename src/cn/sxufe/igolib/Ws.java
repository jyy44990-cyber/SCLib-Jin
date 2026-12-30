package cn.sxufe.igolib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 极简 WebSocket 客户端（RFC6455，文本帧，客户端掩码）。
 * 安卓框架没有 WS API，这里用 SSLSocket 自己握手 + 收发帧，只为实现 prereserve/queue 排队通道。
 */
final class Ws {

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final SecureRandom random = new SecureRandom();

    private Ws() {
    }

    static Ws connect(String wssUrl, Map<String, String> headers, int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
        String rest = wssUrl;
        if (rest.startsWith("wss://")) {
            rest = rest.substring(6);
        } else if (rest.startsWith("ws://")) {
            rest = rest.substring(5);
        } else {
            throw new IOException("不支持的地址：" + wssUrl);
        }

        String hostPort;
        String path;
        int slash = rest.indexOf('/');
        if (slash < 0) {
            hostPort = rest;
            path = "/";
        } else {
            hostPort = rest.substring(0, slash);
            path = rest.substring(slash);
        }
        String host = hostPort;
        int port = 443;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0) {
            host = hostPort.substring(0, colon);
            try {
                port = Integer.parseInt(hostPort.substring(colon + 1));
            } catch (NumberFormatException e) {
                port = 443;
            }
        }

        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                .createSocket(plain, host, port, true);
        ssl.setSoTimeout(readTimeoutMs);
        ssl.startHandshake();

        Ws ws = new Ws();
        ws.socket = ssl;
        ws.in = ssl.getInputStream();
        ws.out = ssl.getOutputStream();

        byte[] keyBytes = new byte[16];
        ws.random.nextBytes(keyBytes);
        String key = android.util.Base64.encodeToString(keyBytes, android.util.Base64.NO_WRAP);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");

        ws.out.write(req.toString().getBytes("UTF-8"));
        ws.out.flush();

        // 读响应头
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int prev3 = 0;
        int prev2 = 0;
        int prev1 = 0;
        while (true) {
            int b = ws.in.read();
            if (b < 0) {
                throw new IOException("WebSocket 握手时连接被关闭");
            }
            head.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                break;
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
            if (head.size() > 16384) {
                throw new IOException("WebSocket 握手响应过长");
            }
        }
        String headText = new String(head.toByteArray(), "UTF-8");
        String firstLine = headText.split("\r\n", 2)[0];
        if (!firstLine.contains(" 101")) {
            throw new IOException("WebSocket 握手失败：" + firstLine);
        }
        return ws;
    }

    synchronized void sendText(String text) throws IOException {
        byte[] payload = text.getBytes("UTF-8");
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81); // FIN + text

        int len = payload.length;
        if (len < 126) {
            frame.write(0x80 | len);
        } else if (len <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((int) (((long) len >> (8 * i)) & 0xFF));
            }
        }

        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask, 0, 4);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        frame.write(masked, 0, len);

        out.write(frame.toByteArray());
        out.flush();
    }

    /** 读一条文本消息；超时/关闭返回 null。 */
    String receiveText(int timeoutMs) throws IOException {
        if (socket != null) {
            socket.setSoTimeout(timeoutMs <= 0 ? 1 : timeoutMs);
        }
        try {
            while (true) {
                int b0 = in.read();
                if (b0 < 0) {
                    return null;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    return null;
                }
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((long) in.read() << 8) | in.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | in.read();
                    }
                }
                if (len < 0 || len > 4 * 1024 * 1024L) {
                    return null;
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask, 4);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload, payload.length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                    }
                }

                if (opcode == 0x8) { // close
                    return null;
                }
                if (opcode == 0x9) { // ping -> pong
                    sendPong(payload);
                    continue;
                }
                if (opcode == 0xA) { // pong
                    continue;
                }
                if (!fin) {
                    // 分片：继续读后续帧拼起来（fragmented text）
                    ByteArrayOutputStream buf = new ByteArrayOutputStream();
                    buf.write(payload, 0, payload.length);
                    while (true) {
                        int cb0 = in.read();
                        int cb1 = in.read();
                        if (cb0 < 0 || cb1 < 0) {
                            return null;
                        }
                        boolean cfin = (cb0 & 0x80) != 0;
                        long clen = cb1 & 0x7F;
                        if (clen == 126) {
                            clen = ((long) in.read() << 8) | in.read();
                        } else if (clen == 127) {
                            clen = 0;
                            for (int i = 0; i < 8; i++) {
                                clen = (clen << 8) | in.read();
                            }
                        }
                        byte[] part = new byte[(int) clen];
                        readFully(part, part.length);
                        buf.write(part, 0, part.length);
                        if (cfin) {
                            break;
                        }
                    }
                    return new String(buf.toByteArray(), "UTF-8");
                }
                return new String(payload, "UTF-8");
            }
        } catch (SocketTimeoutException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    private void sendPong(byte[] payload) {
        try {
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x8A);
            frame.write(0x80 | Math.min(payload.length, 125));
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            frame.write(mask, 0, 4);
            for (int i = 0; i < Math.min(payload.length, 125); i++) {
                frame.write(payload[i] ^ mask[i & 3]);
            }
            out.write(frame.toByteArray());
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private void readFully(byte[] buf, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, read, len - read);
            if (n < 0) {
                throw new IOException("连接已关闭");
            }
            read += n;
        }
    }

    void close() {
        try {
            if (out != null) {
                out.write(new byte[]{(byte) 0x88, (byte) 0x80, 0, 0, 0, 0}); // close 帧
                out.flush();
            }
        } catch (Exception ignored) {
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (Exception ignored) {
        }
    }

    static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }
}
