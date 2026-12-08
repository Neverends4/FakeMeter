package com.avin.fakemeter;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal FTP client (PASV), tailored to FTPiiU: connection test (LIST), upload (STOR),
 * size check (SIZE) and reading the header (RETR of the first N bytes). No third-party
 * library, to keep the APK small.
 */
public class FtpClient implements Closeable {

    public static class Resp {
        public final int code;
        public final String text;
        Resp(int code, String text) { this.code = code; this.text = text; }
        public boolean ok() { return code / 100 == 2 || code == 150 || code == 125; }
    }

    private final String host;
    private final int port;
    private final int timeout;
    private Socket ctrl;
    private BufferedReader reader;
    private BufferedWriter writer;
    private String passiveHost;
    private int passivePort;

    public FtpClient(String host, int port, int timeoutMs) {
        this.host = host;
        this.port = port;
        this.timeout = timeoutMs;
    }

    public void connect() throws IOException {
        ctrl = new Socket();
        ctrl.connect(new InetSocketAddress(host, port), 5000);
        ctrl.setSoTimeout(timeout);
        reader = new BufferedReader(new InputStreamReader(ctrl.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(ctrl.getOutputStream(), StandardCharsets.UTF_8));
        Resp r = read();
        if (r.code / 100 != 2) throw new IOException("greeting " + r.code + " " + r.text);
    }

    public void login(String user, String pass) throws IOException {
        String u = (user == null || user.isEmpty()) ? "anonymous" : user;
        Resp r = command("USER " + u);
        if (r.code == 331) {
            r = command("PASS " + (pass == null ? "" : pass));
        }
        if (r.code / 100 != 2) throw new IOException("login " + r.code + " " + r.text);
        Resp t = command("TYPE I");
        if (t.code / 100 != 2) throw new IOException("type " + t.code);
    }

    public void cwd(String path) throws IOException {
        Resp r = command("CWD " + path);
        if (r.code / 100 != 2) throw new IOException("cwd " + r.code + " " + r.text);
    }

    public String pwd() throws IOException {
        Resp r = command("PWD");
        if (r.code != 257) throw new IOException("pwd " + r.code + " " + r.text);
        return r.text;
    }

    public List<String> list(String path) throws IOException {
        List<String> out = new ArrayList<>();
        Socket d = openData();
        Resp r = command("LIST " + path);
        if (r.code != 150 && r.code != 125) {
            closeQuietly(d);
            throw new IOException("list " + r.code + " " + r.text);
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(d.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) out.add(line);
        }
        read();     // 226
        return out;
    }

    public void stor(String path, byte[] data) throws IOException {
        Socket d = openData();
        Resp r = command("STOR " + path);
        if (r.code != 150 && r.code != 125) {
            closeQuietly(d);
            throw new IOException("stor " + r.code + " " + r.text);
        }
        try {
            d.getOutputStream().write(data);
            d.getOutputStream().flush();
        } finally {
            closeQuietly(d);
        }
        Resp done = read();
        if (done.code / 100 != 2) throw new IOException("stor-finish " + done.code + " " + done.text);
        // FTPiiU only closes and flushes the file after replying 226, so an immediate SIZE can still see the old size.
        // Send NOOP first so the server finishes the previous STOR before we ask.
        sync();
    }

    /** Send NOOP and wait for the reply; flushes the server's file close before the next command. */
    public void sync() throws IOException {
        Resp r = command("NOOP");
        if (r.code / 100 != 2) throw new IOException("noop " + r.code + " " + r.text);
    }

    public long size(String path) throws IOException {
        Resp r = command("SIZE " + path);
        if (r.code != 213) throw new IOException("size " + r.code + " " + r.text);
        try {
            String t = r.text == null ? "" : r.text.trim();
            // Resp.text holds the whole line (e.g. "213 6701"): strip the code first, do not take the first token.
            if (t.startsWith("213")) t = t.substring(3).trim();
            return Long.parseLong(t.split("\\s+")[0]);
        } catch (Exception e) {
            throw new IOException("size parse " + r.text);
        }
    }

    /** Read only the first n bytes to check the rev header without downloading the file. */
    public byte[] head(String path, int n) throws IOException {
        Socket d = openData();
        Resp r = command("RETR " + path);
        if (r.code != 150 && r.code != 125) {
            closeQuietly(d);
            throw new IOException("retr " + r.code + " " + r.text);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (BufferedInputStream in = new BufferedInputStream(d.getInputStream())) {
            byte[] buf = new byte[256];
            int read;
            while (bos.size() < n && (read = in.read(buf)) > 0) {
                int need = Math.min(read, n - bos.size());
                bos.write(buf, 0, need);
            }
        } finally {
            closeQuietly(d);
        }
        try { read(); } catch (IOException ignored) { }
        return bos.toByteArray();
    }

    public void quit() {
        try { command("QUIT"); } catch (IOException ignored) { }
        closeQuietly(ctrl);
    }

    private Socket openData() throws IOException {
        Resp r = command("PASV");
        if (r.code != 227) throw new IOException("pasv " + r.code + " " + r.text);
        parsePasv(r.text);
        Socket d = new Socket();
        d.connect(new InetSocketAddress(passiveHost, passivePort), 5000);
        d.setSoTimeout(timeout);
        return d;
    }

    private void parsePasv(String text) throws IOException {
        int l = text.indexOf('(');
        int r = text.indexOf(')', l + 1);
        if (l < 0 || r < 0) throw new IOException("pasv format " + text);
        String[] parts = text.substring(l + 1, r).split(",");
        if (parts.length != 6) throw new IOException("pasv parts " + text);
        int h1 = Integer.parseInt(parts[0].trim());
        int h2 = Integer.parseInt(parts[1].trim());
        int h3 = Integer.parseInt(parts[2].trim());
        int h4 = Integer.parseInt(parts[3].trim());
        passiveHost = (h1 == 0 && h2 == 0 && h3 == 0 && h4 == 0)
                ? ctrl.getInetAddress().getHostAddress()
                : h1 + "." + h2 + "." + h3 + "." + h4;
        passivePort = Integer.parseInt(parts[4].trim()) * 256 + Integer.parseInt(parts[5].trim());
    }

    private Resp command(String cmd) throws IOException {
        writer.write(cmd + "\r\n");
        writer.flush();
        return read();
    }

    private Resp read() throws IOException {
        String line = reader.readLine();
        if (line == null) throw new IOException("connection closed");
        int code;
        try {
            code = Integer.parseInt(line.substring(0, 3));
        } catch (Exception e) {
            throw new IOException("bad response " + line);
        }
        StringBuilder sb = new StringBuilder(line);
        if (line.length() > 3 && line.charAt(3) == '-') {
            String end = code + " ";
            String l;
            while ((l = reader.readLine()) != null) {
                sb.append('\n').append(l);
                if (l.startsWith(end)) break;
            }
        }
        return new Resp(code, sb.toString());
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (IOException ignored) { }
    }

    @Override
    public void close() {
        closeQuietly(ctrl);
    }
}
