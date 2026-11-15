package com.onix.gamehub;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Tela "Saves e backup": os saves ficam em filesDir, que o Android não mostra no gerenciador de
 * arquivos. Daqui a pessoa leva, traz e passa saves de um jogo para outro.
 *
 * O save de um jogo são os arquivos profiles/<perfil>/saves/<id>.* (o .srm que o GameHub grava e
 * os que algum núcleo grava com o nome da ROM). PSP, GameCube, Wii e PS2 guardam numa pasta
 * própria do emulador dentro de saves/: essa não tem id, mas vai junto no backup completo.
 *
 * Um save substituído ou apagado vai para profiles/<perfil>/lixeira/<id>.*, e "Voltar o save
 * anterior" troca os dois de lugar. O jogo apagado da biblioteca deixa o save (é pequeno): ao
 * adicionar o mesmo arquivo, o id é o mesmo e o save volta sozinho. O nome fica em saves-nomes.json.
 *
 * Backup: um .zip com cobalt-gamehub-backup.json primeiro (nomes dos jogos), os saves, estados,
 * tempo jogado e conquistas de todos os perfis, e as trapaças. Os jogos e o login do
 * RetroAchievements ficam de fora.
 */
final class Saves {

    static final String MANIFEST = "cobalt-gamehub-backup.json";
    /** Um save de cartucho tem poucos KB; um cartão de memória, alguns MB. */
    static final long MAX_SRM = 64L * 1024 * 1024;

    private static final Pattern P = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern IN_ZIP = Pattern.compile("^profiles/(" + P + ")/(saves/.+|states/[0-9a-f]{16}/(auto|[1-4])\\.(state|jpg)|played\\.json|conquistas\\.json)$");
    private static final Pattern CHEATS = Pattern.compile("^cheats/[0-9a-f]{16}\\.json$");

    private Saves() {
    }

    private static File trash(Context c, String profile) {
        File d = new File(Files.profileDir(c, profile), "lixeira");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    /** Os arquivos <id>.* soltos numa pasta (o save de um jogo). */
    private static List<File> of(File dir, String id) {
        List<File> out = new ArrayList<File>();
        File[] list = dir.listFiles();
        if (list != null) for (File f : list) if (f.isFile() && f.getName().startsWith(id + ".") && !f.getName().endsWith(".tmp")) out.add(f);
        return out;
    }

    private static File namesFile(Context c) {
        return new File(c.getFilesDir(), "saves-nomes.json");
    }

    private static synchronized JSONObject names(Context c) {
        try {
            String s = Files.read(namesFile(c));
            if (s != null) return new JSONObject(s);
        } catch (Exception ignored) {
        }
        return new JSONObject();
    }

    /** Guarda nome e console de jogos que podem sair da biblioteca (apagados ou vindos de um backup). */
    static synchronized void remember(Context c, JSONObject games) {
        try {
            JSONObject all = names(c);
            JSONArray ids = games.names();
            for (int i = 0; ids != null && i < ids.length(); i++) {
                String id = ids.getString(i);
                JSONObject g = games.optJSONObject(id);
                if (!Files.ID.matcher(id).matches() || g == null) continue;
                all.put(id, new JSONObject().put("name", g.optString("name")).put("console", g.optString("console")));
            }
            Files.write(namesFile(c), all.toString());
        } catch (Exception ignored) {
        }
    }

    static void remember(Context c, String id, JSONObject game) {
        try {
            remember(c, new JSONObject().put(id, game));
        } catch (Exception ignored) {
        }
    }

    /** Nome e console de cada id: da biblioteca, ou de saves-nomes.json se o jogo saiu dela. */
    private static JSONObject known(Context c) {
        JSONObject out = names(c);
        try {
            JSONArray g = Library.games(c);
            for (int i = 0; i < g.length(); i++) {
                JSONObject o = g.optJSONObject(i);
                if (o == null) continue;
                out.put(o.optString("id"), new JSONObject().put("name", o.optString("name")).put("console", o.optString("console")).put("lib", true));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Os saves do perfil: {games:[{id, name, console, lib, size, time, srm, states, undo}], other}.
     * other: tamanho das pastas dos emuladores (PSP, GameCube, Wii, PS2), que não são de um jogo só.
     */
    static JSONObject list(Context c, String profile) {
        JSONObject r = new JSONObject();
        try {
            JSONObject known = known(c);
            File saves = Files.saves(c, profile), states = new File(Files.profileDir(c, profile), "states"), trash = trash(c, profile);
            Set<String> ids = new HashSet<String>();
            long other = 0;
            File[] list = saves.listFiles();
            if (list != null) for (File f : list) {
                String id = idOf("saves/" + f.getName());
                if (id != null) ids.add(id);
                else if (!f.getName().endsWith(".tmp")) other += Files.size(f);
            }
            list = states.listFiles();
            if (list != null) for (File f : list) if (Files.ID.matcher(f.getName()).matches() && countStates(f) > 0) ids.add(f.getName());
            list = trash.listFiles();
            if (list != null) for (File f : list) if (f.getName().length() > 17 && Files.ID.matcher(f.getName().substring(0, 16)).matches()) ids.add(f.getName().substring(0, 16));
            List<JSONObject> games = new ArrayList<JSONObject>();
            for (String id : ids) {
                JSONObject k = known.optJSONObject(id);
                long size = 0, time = 0;
                boolean srm = false;
                for (File f : of(saves, id)) {
                    size += f.length();
                    time = Math.max(time, f.lastModified());
                    srm = true;
                }
                File sd = new File(states, id);
                int n = countStates(sd);
                if (n > 0) {
                    size += Files.size(sd);
                    File[] st = sd.listFiles();
                    if (st != null) for (File f : st) time = Math.max(time, f.lastModified());
                }
                games.add(new JSONObject().put("id", id)
                        .put("name", k != null ? k.optString("name") : "")
                        .put("console", k != null ? k.optString("console") : "")
                        .put("lib", k != null && k.optBoolean("lib"))
                        .put("size", size).put("time", time).put("srm", srm).put("states", n)
                        .put("undo", !of(trash, id).isEmpty()));
            }
            Collections.sort(games, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return Long.compare(b.optLong("time"), a.optLong("time"));
                }
            });
            r.put("games", new JSONArray(games)).put("other", other);
        } catch (Exception ignored) {
        }
        return r;
    }

    private static int countStates(File dir) {
        int n = 0;
        File[] list = dir.listFiles();
        if (list != null) for (File f : list) if (f.getName().endsWith(".state")) n++;
        return n;
    }

    /** Joga o save atual na lixeira (a cópia anterior que estava lá sai). */
    private static void toTrash(Context c, String profile, String id) {
        File trash = trash(c, profile);
        for (File f : of(trash, id)) f.delete();
        for (File f : of(Files.saves(c, profile), id)) f.renameTo(new File(trash, f.getName()));
    }

    /** O "Continuar" voltaria o save de antes (o estado leva a memória junto): ele sai. */
    private static void dropResume(Context c, String profile, String id) {
        File dir = new File(Files.profileDir(c, profile), "states/" + id);
        new File(dir, "auto.state").delete();
        new File(dir, "auto.jpg").delete();
    }

    /** Passa o save de um jogo para outro (a ISO modificada, outra versão do cartucho…). O de origem fica. */
    static synchronized int copy(Context c, String profile, String from, String to) {
        List<File> src = of(Files.saves(c, profile), from);
        if (src.isEmpty() || from.equals(to)) return 0;
        toTrash(c, profile, to);
        dropResume(c, profile, to);
        int n = 0;
        for (File f : src) {
            byte[] b = Files.readBytes(f);
            if (b != null && Files.write(new File(f.getParentFile(), to + f.getName().substring(16)), b)) n++;
        }
        return n;
    }

    /** Apaga o save (vai para a lixeira, dá para voltar) e os estados salvos (esses não voltam). */
    static synchronized boolean delete(Context c, String profile, String id) {
        toTrash(c, profile, id);
        Files.delete(new File(Files.profileDir(c, profile), "states/" + id));
        return true;
    }

    /** Troca o save atual com o da lixeira (desfaz uma troca, uma importação ou um apagar). */
    static synchronized boolean undo(Context c, String profile, String id) {
        File saves = Files.saves(c, profile), trash = trash(c, profile);
        List<File> old = of(trash, id);
        if (old.isEmpty()) return false;
        File swap = new File(Files.profileDir(c, profile), "lixeira-troca");
        Files.delete(swap);
        swap.mkdirs();
        for (File f : of(saves, id)) f.renameTo(new File(swap, f.getName()));
        for (File f : old) f.renameTo(new File(saves, f.getName()));
        File[] cur = swap.listFiles();
        if (cur != null) for (File f : cur) f.renameTo(new File(trash, f.getName()));
        Files.delete(swap);
        dropResume(c, profile, id);
        return true;
    }

    static File srm(Context c, String profile, String id) {
        return new File(Files.saves(c, profile), id + ".srm");
    }

    /** Nome do arquivo para levar: "Nome do jogo.srm", sem caracteres que o Windows recusa. */
    static String fileName(Context c, String id) {
        JSONObject k = known(c).optJSONObject(id);
        String n = k != null ? k.optString("name") : "";
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "").trim();
        return (n.isEmpty() ? id : n) + ".srm";
    }

    /** Traz um save de fora (.srm, .sav, cartão de memória…) para o jogo. {ok} ou {ok:false, error}. */
    static synchronized JSONObject importSrm(Context c, String profile, String id, InputStream in) {
        JSONObject r = new JSONObject();
        File tmp = new File(Files.saves(c, profile), id + ".srm.tmp");
        try {
            long n = copy(in, tmp, MAX_SRM);
            if (n <= 0) return r.put("ok", false).put("error", n == 0 ? "Esse arquivo está vazio." : "Esse arquivo é grande demais para ser um save.");
            toTrash(c, profile, id);
            dropResume(c, profile, id);
            if (!tmp.renameTo(srm(c, profile, id))) return r.put("ok", false).put("error", "Não deu para guardar o save.");
            return r.put("ok", true);
        } catch (Exception e) {
            try {
                return r.put("ok", false).put("error", "Não deu para ler o arquivo.");
            } catch (Exception ignored) {
                return r;
            }
        } finally {
            tmp.delete();
        }
    }

    /** Copia até max bytes; devolve o tamanho, ou -1 se passou do limite. */
    private static long copy(InputStream in, File to, long max) throws Exception {
        OutputStream o = new FileOutputStream(to);
        long n = 0;
        try {
            byte[] buf = new byte[64 * 1024];
            for (int k; (k = in.read(buf)) > 0;) {
                n += k;
                if (n > max) return -1;
                o.write(buf, 0, k);
            }
            ((FileOutputStream) o).getFD().sync();
        } finally {
            o.close();
        }
        return n;
    }

    /* ---------------- Backup (todos os jogos ou só os escolhidos) ---------------- */

    /** O jogo de um caminho do backup (depois de profiles/<perfil>/), ou null se não é de um jogo só. */
    private static String idOf(String rest) {
        String id = null;
        if (rest.startsWith("saves/") && rest.indexOf('/', 6) < 0) id = rest.length() > 23 && rest.charAt(22) == '.' ? rest.substring(6, 22) : null;
        else if (rest.startsWith("states/") && rest.length() > 24) id = rest.substring(7, 23);
        else if (rest.startsWith("cheats/") && rest.length() > 24) id = rest.substring(7, 23);
        return id != null && Files.ID.matcher(id).matches() ? id : null;
    }

    /** Os ids escolhidos ("a,b,c"); null ou vazio é "todos". */
    static Set<String> ids(String list) {
        if (list == null || list.trim().isEmpty()) return null;
        Set<String> out = new HashSet<String>();
        for (String id : list.split(",")) if (Files.ID.matcher(id.trim()).matches()) out.add(id.trim());
        return out.isEmpty() ? null : out;
    }

    /** O que entra: com escolha, só o que é dos jogos escolhidos (e o tempo jogado deles). */
    private static boolean wanted(String rest, Set<String> only) {
        if (only == null) return true;
        String id = idOf(rest);
        return id != null ? only.contains(id) : rest.equals("played.json");
    }

    private static byte[] playedOf(byte[] data, Set<String> only) {
        if (only == null) return data;
        try {
            JSONObject in = new JSONObject(new String(data, "UTF-8")), out = new JSONObject();
            for (String id : only) if (in.has(id)) out.put(id, in.get(id));
            return out.toString().getBytes("UTF-8");
        } catch (Exception e) {
            return "{}".getBytes();
        }
    }

    static String backupName() {
        return "cobalt-gamehub-saves-" + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(new java.util.Date()) + ".zip";
    }

    static void backup(Context c, OutputStream out, Set<String> only) throws Exception {
        ZipOutputStream z = new ZipOutputStream(out);
        z.setLevel(1);   // saves e estados quase não encolhem; o nível baixo não deixa a TV esperando
        try {
            JSONObject games = new JSONObject();
            JSONObject known = known(c);
            JSONArray ids = known.names();
            for (int i = 0; ids != null && i < ids.length(); i++) {
                if (only != null && !only.contains(ids.getString(i))) continue;
                JSONObject k = known.getJSONObject(ids.getString(i));
                games.put(ids.getString(i), new JSONObject().put("name", k.optString("name")).put("console", k.optString("console")));
            }
            String version = "";
            try {
                version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            } catch (Exception ignored) {
            }
            File profiles = Files.dir(c, "profiles");
            File[] list = profiles.listFiles();
            JSONArray names = new JSONArray();
            if (list != null) for (File p : list) if (P.matcher(p.getName()).matches() && p.isDirectory() && Files.size(p) > 0) names.put(p.getName());
            JSONObject m = new JSONObject().put("app", "cobalt-gamehub").put("format", 1).put("version", version)
                    .put("date", System.currentTimeMillis()).put("profiles", names).put("games", games);
            z.putNextEntry(new ZipEntry(MANIFEST));
            z.write(m.toString(1).getBytes("UTF-8"));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("LEIA-ME.txt"));
            z.write(("Backup dos saves do Cobalt GameHub.\n"
                    + "Para voltar: GameHub > Configurações > Saves e backup > Restaurar backup.\n"
                    + "Os arquivos .srm têm o código do jogo no nome; o nome de cada jogo está em " + MANIFEST + ".\n\n"
                    + "Copia de las partidas de Cobalt GameHub.\n"
                    + "Para recuperarla: GameHub > Ajustes > Partidas y copia > Restaurar copia.\n").getBytes("UTF-8"));
            z.closeEntry();
            if (list != null) for (File p : list) {
                if (!P.matcher(p.getName()).matches() || !p.isDirectory()) continue;
                String base = "profiles/" + p.getName() + "/";
                add(z, new File(p, "saves"), base + "saves/", only);
                add(z, new File(p, "states"), base + "states/", only);
                for (String f : new String[]{"played.json", "conquistas.json"}) add(z, new File(p, f), base + f, only);
            }
            add(z, Files.dir(c, "cheats"), "cheats/", only);
        } finally {
            z.finish();
        }
    }

    private static void add(ZipOutputStream z, File f, String name, Set<String> only) throws Exception {
        if (f.isDirectory()) {
            File[] list = f.listFiles();
            if (list != null) for (File x : list) add(z, x, name + x.getName() + (x.isDirectory() ? "/" : ""), only);
            return;
        }
        Matcher pm = IN_ZIP.matcher(name);
        boolean cheats = CHEATS.matcher(name).matches();
        if (!f.isFile() || f.getName().endsWith(".tmp") || !pm.matches() && !cheats) return;
        String rest = cheats ? name : pm.group(2);
        if (!wanted(rest, only)) return;
        ZipEntry e = new ZipEntry(name);
        e.setTime(f.lastModified());
        z.putNextEntry(e);
        if (only != null && rest.equals("played.json")) {
            byte[] b = Files.readBytes(f);
            z.write(playedOf(b != null ? b : "{}".getBytes(), only));
        } else {
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0;) z.write(buf, 0, n);
            } finally {
                in.close();
            }
        }
        z.closeEntry();
    }

    /**
     * Olha um backup antes de restaurar: {ok, date, games:[{id, name, console, size, lib}], other}
     * ou {ok:false, error:"badfile"}. other: o tamanho do que não é de um jogo só (pastas do PSP,
     * GameCube, Wii e PS2, cartão 2 do PS1, conquistas), que só volta restaurando tudo.
     */
    static JSONObject peek(Context c, InputStream raw) {
        JSONObject r = new JSONObject();
        try {
            ZipInputStream z = new ZipInputStream(raw);
            ZipEntry e = z.getNextEntry();
            if (e == null || !MANIFEST.equals(e.getName())) return r.put("ok", false).put("error", "badfile");
            JSONObject m = new JSONObject(new String(readAll(z, 4L * 1024 * 1024), "UTF-8"));
            if (!"cobalt-gamehub".equals(m.optString("app"))) return r.put("ok", false).put("error", "badfile");
            JSONObject names = m.optJSONObject("games");
            java.util.LinkedHashMap<String, Long> sizes = new java.util.LinkedHashMap<String, Long>();
            long other = 0;
            byte[] buf = new byte[64 * 1024];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                long n = 0;
                for (int k; (k = z.read(buf)) > 0;) n += k;
                Matcher pm = IN_ZIP.matcher(e.getName());
                String rest = CHEATS.matcher(e.getName()).matches() ? e.getName() : pm.matches() ? pm.group(2) : null;
                if (rest == null || rest.equals("played.json")) continue;
                String id = idOf(rest);
                if (id == null) other += n;
                else sizes.put(id, (sizes.containsKey(id) ? sizes.get(id) : 0L) + n);
            }
            Set<String> lib = new HashSet<String>();
            JSONArray g = Library.games(c);
            for (int i = 0; i < g.length(); i++) if (g.optJSONObject(i) != null) lib.add(g.optJSONObject(i).optString("id"));
            JSONArray games = new JSONArray();
            for (java.util.Map.Entry<String, Long> x : sizes.entrySet()) {
                JSONObject k = names != null ? names.optJSONObject(x.getKey()) : null;
                games.put(new JSONObject().put("id", x.getKey()).put("name", k != null ? k.optString("name") : "")
                        .put("console", k != null ? k.optString("console") : "").put("size", x.getValue()).put("lib", lib.contains(x.getKey())));
            }
            return r.put("ok", true).put("date", m.optLong("date")).put("games", games).put("other", other);
        } catch (Exception ex) {
            try {
                return r.put("ok", false).put("error", "badfile");
            } catch (Exception ignored) {
                return r;
            }
        }
    }

    /**
     * Restaura um backup: {ok, saves (jogos com save de cartucho), games (jogos que voltaram), missing} ou {ok:false, error:"badfile"|"space"|"read"}.
     * Os saves do backup ganham dos de agora (os de agora vão para a lixeira); o tempo jogado se
     * junta; as conquistas só entram se o perfil ainda não tem nenhuma.
     * Backup de um perfil só (o celular sempre; a TV quase sempre) entra no perfil aberto agora
     * ("into"): em outro aparelho, o perfil do Onix tem outro código.
     * "only": só os jogos escolhidos (null: tudo).
     */
    static synchronized JSONObject restore(Context c, InputStream raw, long size, String into, Set<String> only) {
        JSONObject r = new JSONObject();
        try {
            if (size > 0 && !Storage.fits(c, size * 2)) return r.put("ok", false).put("error", "space");
            ZipInputStream z = new ZipInputStream(raw);
            ZipEntry e = z.getNextEntry();
            if (e == null || !MANIFEST.equals(e.getName())) return r.put("ok", false).put("error", "badfile");
            JSONObject m = new JSONObject(new String(readAll(z, 4L * 1024 * 1024), "UTF-8"));
            if (!"cobalt-gamehub".equals(m.optString("app"))) return r.put("ok", false).put("error", "badfile");
            JSONArray from = m.optJSONArray("profiles");
            String single = from != null && from.length() == 1 ? from.optString(0) : null;
            into = Files.profile(into);
            JSONObject games = m.optJSONObject("games");
            if (games != null) remember(c, games);
            File root = c.getFilesDir().getCanonicalFile();
            Set<String> touched = new HashSet<String>(), restored = new HashSet<String>();
            int saves = 0;
            while ((e = z.getNextEntry()) != null) {
                String name = e.getName();
                if (e.isDirectory() || name.contains("..") || name.contains("\\")) continue;
                Matcher pm = IN_ZIP.matcher(name);
                boolean cheats = CHEATS.matcher(name).matches();
                if (!pm.matches() && !cheats) continue;
                if (!wanted(cheats ? name : pm.group(2), only)) continue;
                if (pm.matches() && pm.group(1).equals(single)) name = "profiles/" + into + "/" + pm.group(2);
                File dest = new File(root, name).getCanonicalFile();
                if (!dest.getPath().startsWith(root.getPath() + File.separator)) continue;
                byte[] data = readAll(z, 1200L * 1024 * 1024);
                if (!Storage.fits(c, data.length)) return r.put("ok", false).put("error", "space").put("saves", saves);
                if (cheats) {
                    Files.write(dest, data);
                    continue;
                }
                String profile = pm.group(1).equals(single) ? into : pm.group(1), rest = pm.group(2);
                String gid = idOf(rest);
                if (gid != null) restored.add(gid);
                dest.getParentFile().mkdirs();
                if (rest.equals("played.json")) {
                    mergePlayed(dest, playedOf(data, only));
                } else if (rest.equals("conquistas.json")) {
                    if (!dest.isFile()) Files.write(dest, data);
                } else if (rest.startsWith("saves/")) {
                    String file = rest.substring(6);
                    // O save de um jogo: o de agora vai para a lixeira uma vez só (o .srm e os outros juntos).
                    if (!file.contains("/") && file.length() > 17 && Files.ID.matcher(file.substring(0, 16)).matches()) {
                        String id = file.substring(0, 16);
                        if (touched.add(profile + "/" + id)) {
                            toTrash(c, profile, id);
                            dropResume(c, profile, id);
                            saves++;
                        }
                    }
                    Files.write(dest, data);
                } else {
                    Files.write(dest, data);
                }
                if (e.getTime() > 0) dest.setLastModified(e.getTime());
            }
            Set<String> lib = new HashSet<String>();
            JSONArray g = Library.games(c);
            for (int i = 0; i < g.length(); i++) lib.add(g.optJSONObject(i) != null ? g.optJSONObject(i).optString("id") : "");
            int missing = 0;
            for (String id : restored) if (!lib.contains(id)) missing++;
            return r.put("ok", true).put("saves", saves).put("games", restored.size()).put("missing", missing);
        } catch (Exception ex) {
            try {
                return r.put("ok", false).put("error", "read");
            } catch (Exception ignored) {
                return r;
            }
        }
    }

    private static byte[] readAll(InputStream in, long max) throws Exception {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0;) {
            o.write(buf, 0, n);
            if (o.size() > max) throw new Exception("grande");
        }
        return o.toByteArray();
    }

    /** Tempo jogado: fica o maior de cada jogo; favorito, se for em qualquer um dos dois. */
    private static void mergePlayed(File dest, byte[] data) {
        try {
            JSONObject in = new JSONObject(new String(data, "UTF-8"));
            String s = Files.read(dest);
            JSONObject cur = s != null ? new JSONObject(s) : new JSONObject();
            JSONArray ids = in.names();
            for (int i = 0; ids != null && i < ids.length(); i++) {
                String id = ids.getString(i);
                JSONObject a = in.optJSONObject(id), b = cur.optJSONObject(id);
                if (a == null) continue;
                if (b == null) {
                    cur.put(id, a);
                    continue;
                }
                b.put("last", Math.max(a.optLong("last"), b.optLong("last")));
                b.put("time", Math.max(a.optLong("time"), b.optLong("time")));
                if (a.optBoolean("fav")) b.put("fav", true);
            }
            Files.write(dest, cur.toString());
        } catch (Exception ignored) {
        }
    }
}
