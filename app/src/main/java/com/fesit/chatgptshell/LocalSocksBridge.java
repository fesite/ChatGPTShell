package com.fesit.chatgptshell;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.IDN;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

// WebView's built-in SOCKS5 client only offers "no authentication", so authenticated
// SOCKS5 proxies are reached through this loopback HTTP proxy instead.
final class LocalSocksBridge {
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int HANDSHAKE_TIMEOUT_MS = 15000;
    private static final int BUFFER_SIZE = 8192;
    private static final int MAX_HEAD_BYTES = 65536;
    private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};

    private final String upstreamHost;
    private final int upstreamPort;
    private final String username;
    private final String password;
    private final Set<Socket> openSockets = Collections.synchronizedSet(new HashSet<>());

    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService workers;

    LocalSocksBridge(String upstreamHost, int upstreamPort, String username, String password) {
        this.upstreamHost = stripBrackets(upstreamHost);
        this.upstreamPort = upstreamPort;
        this.username = username != null ? username : "";
        this.password = password != null ? password : "";
    }

    int start() throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        serverSocket = server;
        running = true;
        workers = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "socks-bridge");
            thread.setDaemon(true);
            return thread;
        });
        Thread acceptThread = new Thread(() -> acceptLoop(server), "socks-bridge-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return server.getLocalPort();
    }

    void stop() {
        running = false;
        ServerSocket server = serverSocket;
        serverSocket = null;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        ExecutorService pool = workers;
        workers = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        synchronized (openSockets) {
            for (Socket socket : openSockets) {
                closeQuietly(socket);
            }
            openSockets.clear();
        }
    }

    private void acceptLoop(ServerSocket server) {
        while (running) {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (!running) {
                    return;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    return;
                }
                continue;
            }
            ExecutorService pool = workers;
            if (pool == null || !running) {
                closeQuietly(client);
                return;
            }
            openSockets.add(client);
            try {
                pool.execute(() -> handleClient(client));
            } catch (RejectedExecutionException e) {
                openSockets.remove(client);
                closeQuietly(client);
            }
        }
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        OutputStream clientOut = null;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            clientOut = client.getOutputStream();

            HeadResult request = readHead(clientIn);
            if (request == null) {
                return;
            }
            String headText = new String(request.head, StandardCharsets.ISO_8859_1);
            String[] lines = headText.split("\r\n");
            String[] requestLine = lines[0].split(" ");
            if (requestLine.length < 3) {
                writeStatus(clientOut, "400 Bad Request");
                return;
            }
            boolean connect = "CONNECT".equalsIgnoreCase(requestLine[0]);
            String[] authority;
            if (connect) {
                authority = splitAuthority(requestLine[1], 443);
            } else {
                authority = splitAuthority(plainTargetAuthority(requestLine[1], lines), 80);
            }
            if (authority == null) {
                writeStatus(clientOut, "400 Bad Request");
                return;
            }
            int targetPort;
            try {
                targetPort = Integer.parseInt(authority[1]);
            } catch (NumberFormatException e) {
                writeStatus(clientOut, "400 Bad Request");
                return;
            }

            upstream = new Socket();
            openSockets.add(upstream);
            upstream.connect(new InetSocketAddress(InetAddress.getByName(upstreamHost), upstreamPort),
                    CONNECT_TIMEOUT_MS);
            upstream.setTcpNoDelay(true);
            upstream.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            InputStream upstreamIn = upstream.getInputStream();
            OutputStream upstreamOut = upstream.getOutputStream();

            socksConnect(upstreamIn, upstreamOut, authority[0], targetPort);

            upstream.setSoTimeout(0);
            client.setSoTimeout(0);
            if (connect) {
                clientOut.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: ChatGPTShell\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                clientOut.flush();
            } else {
                upstreamOut.write(request.head);
            }
            if (request.extra.length > 0) {
                upstreamOut.write(request.extra);
            }
            if (!connect) {
                upstreamOut.flush();
            }

            relay(client, upstream);
        } catch (Exception e) {
            if (clientOut != null) {
                try {
                    writeStatus(clientOut, "502 Bad Gateway");
                } catch (IOException ignored) {
                }
            }
        } finally {
            closeTracked(client);
            if (upstream != null) {
                closeTracked(upstream);
            }
        }
    }

    private void relay(Socket client, Socket upstream) {
        Thread upstreamToClient = new Thread(() -> pipe(upstream, client), "socks-bridge-down");
        upstreamToClient.setDaemon(true);
        upstreamToClient.start();
        pipe(client, upstream);
        try {
            upstreamToClient.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pipe(Socket from, Socket to) {
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            to.shutdownOutput();
        } catch (IOException ignored) {
        }
    }

    private void socksConnect(InputStream in, OutputStream out, String targetHost, int targetPort)
            throws IOException {
        boolean hasAuth = !username.isEmpty();
        if (hasAuth) {
            out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        } else {
            out.write(new byte[]{0x05, 0x01, 0x00});
        }
        out.flush();
        byte[] greeting = readFully(in, 2);
        if ((greeting[0] & 0xFF) != 0x05) {
            throw new IOException("Unexpected SOCKS version");
        }
        int method = greeting[1] & 0xFF;
        if (method == 0x02) {
            if (!hasAuth) {
                throw new IOException("SOCKS proxy requires authentication");
            }
            byte[] user = username.getBytes(StandardCharsets.UTF_8);
            byte[] pass = password.getBytes(StandardCharsets.UTF_8);
            if (user.length > 255 || pass.length > 255) {
                throw new IOException("SOCKS credentials too long");
            }
            ByteArrayOutputStream auth = new ByteArrayOutputStream(3 + user.length + pass.length);
            auth.write(0x01);
            auth.write(user.length);
            auth.write(user, 0, user.length);
            auth.write(pass.length);
            auth.write(pass, 0, pass.length);
            out.write(auth.toByteArray());
            out.flush();
            byte[] authReply = readFully(in, 2);
            if ((authReply[0] & 0xFF) != 0x01 || authReply[1] != 0x00) {
                throw new IOException("SOCKS authentication failed");
            }
        } else if (method != 0x00) {
            throw new IOException("SOCKS proxy rejected authentication methods");
        }

        byte[] address = encodeAddress(targetHost);
        ByteArrayOutputStream request = new ByteArrayOutputStream(7 + address.length);
        request.write(0x05);
        request.write(0x01);
        request.write(0x00);
        request.write(address, 0, address.length);
        request.write((targetPort >> 8) & 0xFF);
        request.write(targetPort & 0xFF);
        out.write(request.toByteArray());
        out.flush();

        byte[] reply = readFully(in, 4);
        if ((reply[0] & 0xFF) != 0x05 || reply[1] != 0x00) {
            throw new IOException("SOCKS connect failed");
        }
        int addressType = reply[3] & 0xFF;
        int skip;
        if (addressType == 0x01) {
            skip = 4;
        } else if (addressType == 0x04) {
            skip = 16;
        } else if (addressType == 0x03) {
            skip = readFully(in, 1)[0] & 0xFF;
        } else {
            throw new IOException("Unexpected SOCKS address type");
        }
        readFully(in, skip + 2);
    }

    private static byte[] encodeAddress(String host) throws IOException {
        String value = stripBrackets(host);
        if (value.indexOf(':') >= 0) {
            byte[] raw = InetAddress.getByName(value).getAddress();
            if (raw.length == 4) {
                return new byte[]{0x01, raw[0], raw[1], raw[2], raw[3]};
            }
            byte[] result = new byte[17];
            result[0] = 0x04;
            System.arraycopy(raw, 0, result, 1, 16);
            return result;
        }
        byte[] ipv4 = parseIpv4(value);
        if (ipv4 != null) {
            return new byte[]{0x01, ipv4[0], ipv4[1], ipv4[2], ipv4[3]};
        }
        byte[] domain = IDN.toASCII(value, IDN.ALLOW_UNASSIGNED).getBytes(StandardCharsets.US_ASCII);
        if (domain.length == 0 || domain.length > 255) {
            throw new IOException("Invalid target host");
        }
        byte[] result = new byte[2 + domain.length];
        result[0] = 0x03;
        result[1] = (byte) domain.length;
        System.arraycopy(domain, 0, result, 2, domain.length);
        return result;
    }

    private static byte[] parseIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] result = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            for (int j = 0; j < part.length(); j++) {
                if (!Character.isDigit(part.charAt(j))) {
                    return null;
                }
            }
            int number = Integer.parseInt(part);
            if (number > 255) {
                return null;
            }
            result[i] = (byte) number;
        }
        return result;
    }

    private static String plainTargetAuthority(String requestTarget, String[] lines) {
        if (requestTarget.startsWith("http://")) {
            String rest = requestTarget.substring(7);
            int end = rest.length();
            for (char stop : new char[]{'/', '?', '#'}) {
                int index = rest.indexOf(stop);
                if (index >= 0 && index < end) {
                    end = index;
                }
            }
            return rest.substring(0, end);
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.regionMatches(true, 0, "Host:", 0, 5)) {
                return line.substring(5).trim();
            }
        }
        return null;
    }

    private static String[] splitAuthority(String authority, int defaultPort) {
        if (authority == null) {
            return null;
        }
        String value = authority.trim();
        if (value.isEmpty()) {
            return null;
        }
        String host;
        String portText = null;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close <= 1) {
                return null;
            }
            host = value.substring(1, close);
            String rest = value.substring(close + 1);
            if (rest.startsWith(":")) {
                portText = rest.substring(1);
            } else if (!rest.isEmpty()) {
                return null;
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                host = value.substring(0, colon);
                portText = value.substring(colon + 1);
            } else {
                host = value;
            }
        }
        if (host.isEmpty()) {
            return null;
        }
        String port = portText != null ? portText : String.valueOf(defaultPort);
        if (port.isEmpty() || port.length() > 5) {
            return null;
        }
        for (int i = 0; i < port.length(); i++) {
            if (!Character.isDigit(port.charAt(i))) {
                return null;
            }
        }
        int number = Integer.parseInt(port);
        if (number < 1 || number > 65535) {
            return null;
        }
        return new String[]{host, String.valueOf(number)};
    }

    private static HeadResult readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
        byte[] chunk = new byte[1024];
        while (buffer.size() < MAX_HEAD_BYTES) {
            int read = in.read(chunk);
            if (read == -1) {
                return null;
            }
            buffer.write(chunk, 0, read);
            byte[] data = buffer.toByteArray();
            int end = indexOfHeadEnd(data);
            if (end >= 0) {
                return new HeadResult(
                        Arrays.copyOfRange(data, 0, end + HEAD_END.length),
                        Arrays.copyOfRange(data, end + HEAD_END.length, data.length));
            }
        }
        return null;
    }

    private static int indexOfHeadEnd(byte[] data) {
        for (int i = 0; i <= data.length - HEAD_END.length; i++) {
            if (data[i] == HEAD_END[0] && data[i + 1] == HEAD_END[1]
                    && data[i + 2] == HEAD_END[2] && data[i + 3] == HEAD_END[3]) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read == -1) {
                throw new IOException("Unexpected end of stream");
            }
            offset += read;
        }
        return data;
    }

    private static void writeStatus(OutputStream out, String status) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private void closeTracked(Socket socket) {
        openSockets.remove(socket);
        closeQuietly(socket);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static String stripBrackets(String value) {
        if (value != null && value.length() > 2 && value.startsWith("[") && value.endsWith("]")) {
            return value.substring(1, value.length() - 1);
        }
        return value != null ? value : "";
    }

    private static final class HeadResult {
        final byte[] head;
        final byte[] extra;

        HeadResult(byte[] head, byte[] extra) {
            this.head = head;
            this.extra = extra;
        }
    }
}
