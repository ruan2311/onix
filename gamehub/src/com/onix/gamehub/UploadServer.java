package com.onix.gamehub;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.Semaphore;

/**
 * Envio de jogos pelo celular: só fica ligado enquanto a tela "Adicionar jogos" está aberta.
 * O QR leva a http://<ip>:8770/#k=<chave>; a chave (128 bits, nova a cada abertura da tela) fica
 * no fragmento da URL, que o navegador não manda na rede, e volta no cabeçalho X-Key.
 * Quem digita só o endereço (sem o QR) usa o código de 6 números que a TV mostra: a página manda
 * o código no X-Key e recebe a chave de volta. 5 códigos errados trocam o código (e a TV mostra o
 * novo), para ninguém na rede ficar tentando.
 * Cada arquivo vai num PUT /api/upload?name=<nome> e é gravado direto num arquivo temporário.
 */
final class UploadServer {

    interface Host {
        /** {"type":"start|progress|done","name","size","sent", e o resultado do Importer no done} */
        void event(JSONObject e);

        /** Login do RetroAchievements digitado no celular (página /ra): {ok, user} ou {ok:false, error}. */
        JSONObject raLogin(String user, String password);

        /** A página /saves mudou algum save ({type, ok…}): a tela da TV se atualiza. */
        void savesChanged(JSONObject e);

        /** Perfil aberto na TV: é dele o save de um jogo que o celular leva ou traz. */
        String profile();
    }

    private static final int PORT = 8770, MAX_CONN = 4, MAX_HEADER = 8 * 1024;
    /** Um disco de PS1 (.bin ou .chd) ou um fliperama grande cabe; o Storage confere o espaço. */
    static final long MAX_UPLOAD = 1200L * 1024 * 1024;

    /** O .cue antes dos .bin, para o .bin pequeno de um disco não virar jogo de Mega Drive. */
    static void cueFirst(java.util.List<Object[]> files) {
        java.util.Collections.sort(files, new java.util.Comparator<Object[]>() {
            @Override
            public int compare(Object[] a, Object[] b) {
                boolean ca = "cue".equals(Consoles.extension((String) a[1])), cb = "cue".equals(Consoles.extension((String) b[1]));
                return ca == cb ? 0 : ca ? -1 : 1;
            }
        });
    }

    private final Context ctx;
    private final Host host;
    private final SecureRandom random = new SecureRandom();
    private final Semaphore slots = new Semaphore(MAX_CONN);
    private volatile ServerSocket socket;
    private volatile int port;
    private volatile String key, code;
    private int codeFails;
    private final java.util.HashMap<String, byte[]> pages = new java.util.HashMap<>();

    UploadServer(Context ctx, Host host) {
        this.ctx = ctx.getApplicationContext();
        this.host = host;
    }

    /** Liga com uma chave nova e devolve {"url"} para o QR ("" sem rede). */
    synchronized JSONObject start() {
        stop();
        byte[] b = new byte[16];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        key = sb.toString();
        newCode();
        for (int p = PORT; p < PORT + 5 && socket == null; p++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p), 8);
                socket = s;
                port = p;
            } catch (Exception ignored) {
            }
        }
        final ServerSocket s = socket;
        if (s != null) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    accept(s);
                }
            }, "gamehub-upload");
            t.start();
        }
        JSONObject o = new JSONObject();
        try {
            String ip = localIp();
            o.put("url", ip == null || s == null ? "" : "http://" + ip + ":" + port + "/#k=" + key);
            o.put("ip", ip == null ? "" : ip + ":" + port);
            o.put("code", code);
        } catch (Exception ignored) {
        }
        return o;
    }

    synchronized void stop() {
        ServerSocket s = socket;
        socket = null;
        key = null;
        code = null;
        if (s != null) try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    private synchronized void newCode() {
        code = String.format(Locale.ROOT, "%06d", random.nextInt(1000000));
        codeFails = 0;
    }

    /** Chave do QR, ou o código de 6 números. Código errado conta; no 5º, a TV ganha um novo. */
    private boolean authorized(String k) {
        String current = key, c = code;
        if (current == null || k == null) return false;
        if (current.equals(k) || k.equals(c)) return true;
        if (k.matches("^\\d{6}$")) {
            boolean changed = false;
            synchronized (this) {
                if (++codeFails >= 5 && key != null) {
                    newCode();
                    changed = true;
                }
            }
            if (changed) try {
                host.event(new JSONObject().put("type", "code").put("code", code));
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private void accept(ServerSocket s) {
        while (socket == s) {
            final Socket c;
            try {
                c = s.accept();
            } catch (Exception e) {
                break;
            }
            if (!slots.tryAcquire()) {
                close(c);
                continue;
            }
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        serve(c);
                    } finally {
                        slots.release();
                        close(c);
                    }
                }
            }, "gamehub-upload-conn").start();
        }
    }

    private void serve(Socket c) {
        try {
            c.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 3) return;
            String method = req[0], path = req[1], query = "";
            int q = path.indexOf('?');
            if (q >= 0) {
                query = path.substring(q + 1);
                path = path.substring(0, q);
            }
            long length = -1;
            String k = null;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = lines[i].substring(colon + 1).trim();
                if (name.equals("content-length")) length = Long.parseLong(value);
                else if (name.equals("x-key")) k = value;
            }
            if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
                send(c, 200, "text/html; charset=utf-8", page("upload.html"));
                return;
            }
            if (method.equals("GET") && path.equals("/ra")) {   // entrar no RetroAchievements pelo celular
                send(c, 200, "text/html; charset=utf-8", page("ra-login.html"));
                return;
            }
            if (method.equals("GET") && path.equals("/saves")) {   // saves e backup pelo celular
                send(c, 200, "text/html; charset=utf-8", page("saves.html"));
                return;
            }
            if (!authorized(k)) {
                json(c, 403, "{\"error\":\"key\"}");
                return;
            }
            if (method.equals("GET") && path.equals("/api/info")) {
                JSONObject o = Storage.info(ctx);
                o.put("k", key);   // entrou pelo código: a página passa a usar a chave
                o.put("es", "es".equals(Locale.getDefault().getLanguage()));
                json(c, 200, o.toString());
                return;
            }
            if (method.equals("POST") && path.equals("/api/ra-login")) {
                if (length <= 0 || length > 4096) {
                    json(c, 413, "{}");
                    return;
                }
                byte[] b = new byte[(int) length];
                int got = 0;
                for (int n; got < b.length && (n = in.read(b, got, b.length - got)) > 0;) got += n;
                JSONObject o = new JSONObject(new String(b, 0, got, "UTF-8"));
                JSONObject r = host.raLogin(o.optString("user"), o.optString("pass"));
                json(c, 200, r.toString());
                if (r.optBoolean("ok")) stop();   // entrou: a TV fecha o servidor
                return;
            }
            if (path.startsWith("/api/saves") || path.equals("/api/backup") || path.startsWith("/api/restore") || path.equals("/api/save")) {
                saves(c, in, method, path, query, length);
                return;
            }
            if (method.equals("PUT") && path.equals("/api/upload")) {
                upload(c, in, query, length);
                return;
            }
            json(c, 404, "{}");
        } catch (Exception ignored) {
        }
    }

    private void upload(Socket c, InputStream in, String query, long length) throws Exception {
        String name = null;
        for (String part : query.split("&")) {
            if (part.startsWith("name=")) name = URLDecoder.decode(part.substring(5), "UTF-8");
        }
        if (name != null) name = new File(name.replace('\\', '/')).getName();
        if (name == null || name.isEmpty() || name.length() > 200) {
            json(c, 400, "{\"ok\":false,\"error\":\"Arquivo sem nome.\"}");
            return;
        }
        boolean zip = "zip".equals(Consoles.extension(name));
        if (!zip && Consoles.byExtension(name) == null) {
            json(c, 415, new JSONObject().put("ok", false).put("name", name).put("error", "Esse tipo de arquivo não é de nenhum console do GameHub.").toString());
            return;
        }
        if (length <= 0 || length > MAX_UPLOAD) {
            json(c, 413, new JSONObject().put("ok", false).put("name", name).put("error", "Arquivo grande demais.").toString());
            return;
        }
        if (!Storage.fits(ctx, length * (zip ? 2 : 1))) {
            json(c, 507, new JSONObject().put("ok", false).put("name", name).put("error", "Sem espaço seguro na TV para esse jogo.").toString());
            return;
        }
        host.event(new JSONObject().put("type", "start").put("name", name).put("size", length));
        File tmp = new File(Files.dir(ctx, "incoming"), Long.toHexString(random.nextLong()) + ".part");
        OutputStream o = new FileOutputStream(tmp);
        long got = 0, lastEvent = 0;
        boolean done = false;
        try {
            byte[] buf = new byte[64 * 1024];
            while (got < length) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, length - got));
                if (n < 0) break;
                o.write(buf, 0, n);
                got += n;
                long now = System.currentTimeMillis();
                if (now - lastEvent > 250) {
                    lastEvent = now;
                    host.event(new JSONObject().put("type", "progress").put("name", name).put("size", length).put("sent", got));
                }
            }
            done = true;
        } finally {
            o.close();
            // A conexão caiu (a tela do celular apagou, o Wi-Fi oscilou): o pedaço recebido não fica.
            if (!done) tmp.delete();
        }
        if (got != length) {
            tmp.delete();
            host.event(new JSONObject().put("type", "done").put("name", name).put("ok", false).put("error", "O envio parou no meio."));
            return;
        }
        JSONObject r = Importer.add(ctx, tmp, name);
        if (!r.has("name")) r.put("name", name);
        r.put("file", name);
        host.event(new JSONObject(r.toString()).put("type", "done"));
        json(c, 200, r.toString());
    }

    /**
     * Página /saves: lista, backup (GET /api/backup?ids= baixa os escolhidos ou tudo), restaurar em
     * dois passos (PUT /api/restore guarda o .zip e devolve os jogos dele; POST /api/restore-apply?ids=
     * restaura os marcados) e o save de um jogo (/api/save?id=).
     */
    private void saves(Socket c, InputStream in, String method, String path, String query, long length) throws Exception {
        String id = null, ids = null;
        for (String part : query.split("&")) {
            if (part.startsWith("id=")) id = part.substring(3);
            else if (part.startsWith("ids=")) ids = URLDecoder.decode(part.substring(4), "UTF-8");
        }
        String profile = host.profile();
        if (method.equals("GET") && path.equals("/api/saves")) {
            json(c, 200, Saves.list(ctx, profile).put("es", "es".equals(Locale.getDefault().getLanguage())).toString());
            return;
        }
        if (method.equals("GET") && path.equals("/api/backup")) {
            File tmp = new File(ctx.getCacheDir(), "saves-backup.zip");
            OutputStream o = new FileOutputStream(tmp);
            try {
                Saves.backup(ctx, o, Saves.ids(ids));
            } finally {
                o.close();
            }
            try {
                sendFile(c, "application/zip", tmp, Saves.backupName());
            } finally {
                tmp.delete();
            }
            return;
        }
        if (method.equals("PUT") && path.equals("/api/restore")) {
            if (length <= 0 || length > MAX_UPLOAD) {
                json(c, 413, "{\"ok\":false,\"error\":\"big\"}");
                return;
            }
            File tmp = pendingRestore();
            if (!receive(in, tmp, length)) {
                tmp.delete();
                return;
            }
            InputStream fin = new java.io.FileInputStream(tmp);
            JSONObject r;
            try {
                r = Saves.peek(ctx, fin);
            } finally {
                fin.close();
            }
            if (!r.optBoolean("ok")) tmp.delete();
            json(c, 200, r.toString());
            return;
        }
        if (method.equals("POST") && path.equals("/api/restore-apply")) {
            File tmp = pendingRestore();
            if (!tmp.isFile()) {
                json(c, 410, "{\"ok\":false,\"error\":\"read\"}");
                return;
            }
            JSONObject r;
            try {
                InputStream fin = new java.io.FileInputStream(tmp);
                try {
                    r = Saves.restore(ctx, fin, tmp.length(), profile, Saves.ids(ids));
                } finally {
                    fin.close();
                }
            } finally {
                tmp.delete();
            }
            host.savesChanged(new JSONObject(r.toString()).put("type", "restore").put("state", "done").put("phone", true));
            json(c, 200, r.toString());
            return;
        }
        if (id == null || !Files.ID.matcher(id).matches()) {
            json(c, 400, "{}");
            return;
        }
        if (method.equals("GET") && path.equals("/api/save")) {
            File f = Saves.srm(ctx, profile, id);
            if (!f.isFile()) json(c, 404, "{}");
            else sendFile(c, "application/octet-stream", f, Saves.fileName(ctx, id));
            return;
        }
        if (method.equals("PUT") && path.equals("/api/save")) {
            if (length <= 0 || length > Saves.MAX_SRM) {
                json(c, 413, "{\"ok\":false,\"error\":\"Esse arquivo é grande demais para ser um save.\"}");
                return;
            }
            JSONObject r = Saves.importSrm(ctx, profile, id, new LimitedInput(in, length));
            host.savesChanged(new JSONObject(r.toString()).put("type", "import").put("state", "done").put("phone", true));
            json(c, 200, r.toString());
            return;
        }
        json(c, 404, "{}");
    }

    /** O backup que o celular mandou, esperando a pessoa marcar os jogos (um só por vez). */
    private File pendingRestore() {
        return new File(Files.dir(ctx, "incoming"), "restaurar.zip");
    }

    /** Recebe exatamente length bytes; se a conexão cair, o pedaço não fica. */
    private static boolean receive(InputStream in, File to, long length) throws Exception {
        OutputStream o = new FileOutputStream(to);
        long got = 0;
        try {
            byte[] buf = new byte[64 * 1024];
            while (got < length) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, length - got));
                if (n < 0) break;
                o.write(buf, 0, n);
                got += n;
            }
        } finally {
            o.close();
        }
        return got == length;
    }

    /** Lê só o corpo do pedido (o resto da conexão não é do arquivo). */
    private static final class LimitedInput extends java.io.FilterInputStream {
        private long left;

        LimitedInput(InputStream in, long length) {
            super(in);
            left = length;
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            if (left <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }

        @Override
        public int read() throws java.io.IOException {
            if (left <= 0) return -1;
            int n = super.read();
            if (n >= 0) left--;
            return n;
        }
    }

    private static void sendFile(Socket c, String type, File f, String name) throws Exception {
        String ascii = name.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "");
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + f.length() + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20") + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = c.getOutputStream();
        out.write(head.getBytes("UTF-8"));
        InputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0;) out.write(buf, 0, n);
        } finally {
            in.close();
        }
        out.flush();
    }

    private synchronized byte[] page(String name) throws Exception {
        byte[] page = pages.get(name);
        if (page == null) {
            InputStream in = ctx.getAssets().open(name);
            try {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                page = o.toByteArray();
                pages.put(name, page);
            } finally {
                in.close();
            }
        }
        return page;
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int a = 0, b = 0, cc = 0, d;
        while ((d = in.read()) >= 0) {
            out.write(d);
            if (out.size() > MAX_HEADER) return null;
            if (a == '\r' && b == '\n' && cc == '\r' && d == '\n') return out.toString("UTF-8");
            a = b;
            b = cc;
            cc = d;
        }
        return null;
    }

    private static void json(Socket c, int code, String body) throws Exception {
        send(c, code, "application/json; charset=utf-8", body.getBytes("UTF-8"));
    }

    private static void send(Socket c, int code, String type, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Erro") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Referrer-Policy: no-referrer\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = c.getOutputStream();
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static void close(Socket c) {
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }

    /** IPv4 da rede de casa (Wi-Fi ou cabo), como no Onix. */
    static String localIp() {
        try {
            String fallback = null;
            Enumeration<NetworkInterface> list = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(list)) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String name = ni.getName();
                    if (name.startsWith("wlan") || name.startsWith("eth")) return a.getHostAddress();
                    if (fallback == null) fallback = a.getHostAddress();
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }
}
