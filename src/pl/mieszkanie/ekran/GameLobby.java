package pl.mieszkanie.ekran;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dobieranie graczy do gier sieciowych - to samo co center/games.py w Kiosk Center (tam opis
 * ramek). Gra zaczyna się, gdy dwa tablety zgłoszą tę samą grę; pierwszy wybiera stronę.
 *
 * Sama logika, bez sieci: metody zwracają ramki do wysłania. Tablet rozpoznawany jest po nazwie.
 * Wołać z jednego wątku naraz (GameService synchronizuje).
 */
final class GameLobby {
    /** Ramka dla tabletu o podanej nazwie. */
    static final class Out {
        final String to;
        final JSONObject frame;

        Out(String to, JSONObject frame) {
            this.to = to;
            this.frame = frame;
        }
    }

    private static final class Entry {
        String name;
        String nick;
        int side = -1;
    }

    private static final class Session {
        String game;
        String a;
        String b;
    }

    private final Map<String, List<Entry>> waiting = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new HashMap<>();

    List<Out> request(String name, String game, String nick) throws JSONException {
        List<Out> out = new ArrayList<>();
        if (game.isEmpty()) {
            return out;
        }
        out.addAll(cancel(name, ""));
        out.addAll(endSessions(name));
        List<Entry> queue = waiting.get(game);
        if (queue == null) {
            queue = new ArrayList<>();
            waiting.put(game, queue);
        }
        Entry e = new Entry();
        e.name = name;
        e.nick = nick.isEmpty() ? name : nick;
        queue.add(e);
        out.add(new Out(name, wait(game, queue.size() == 1)));
        out.addAll(match(game));
        return out;
    }

    List<Out> side(String name, String game, int side) throws JSONException {
        List<Entry> queue = waiting.get(game);
        if (queue == null || !queue.get(0).name.equals(name) || (side != 0 && side != 1)) {
            return new ArrayList<>();
        }
        queue.get(0).side = side;
        return match(game);
    }

    /** Wycofanie zgłoszenia; pusta nazwa gry - wszystkich zgłoszeń tabletu. */
    List<Out> cancel(String name, String game) throws JSONException {
        List<Out> out = new ArrayList<>();
        Iterator<Map.Entry<String, List<Entry>>> it = waiting.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, List<Entry>> w = it.next();
            if (!game.isEmpty() && !game.equals(w.getKey())) {
                continue;
            }
            List<Entry> queue = w.getValue();
            boolean wasFirst = queue.get(0).name.equals(name);
            queue.removeIf(e -> e.name.equals(name));
            if (queue.isEmpty()) {
                it.remove();
            } else if (wasFirst) {                  // następny w kolejce wybiera stronę
                out.add(new Out(queue.get(0).name, wait(w.getKey(), true)));
            }
        }
        return out;
    }

    /** Gracz sam zakończył partię (ramka "leave" poszła już do drugiego tabletu). */
    void left(String session) {
        sessions.remove(session);
    }

    /** Tablet się rozłączył. */
    List<Out> drop(String name) throws JSONException {
        List<Out> out = cancel(name, "");
        out.addAll(endSessions(name));
        return out;
    }

    int playing() {
        return sessions.size();
    }

    int waitingCount() {
        int n = 0;
        for (List<Entry> q : waiting.values()) {
            n += q.size();
        }
        return n;
    }

    private List<Out> endSessions(String name) throws JSONException {
        List<Out> out = new ArrayList<>();
        Iterator<Map.Entry<String, Session>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Session> e = it.next();
            Session s = e.getValue();
            if (s.a.equals(name) || s.b.equals(name)) {
                it.remove();
                String other = s.a.equals(name) ? s.b : s.a;
                JSONObject msg = new JSONObject().put("type", "leave").put("game", s.game)
                        .put("session", e.getKey()).put("to", other);
                out.add(new Out(other, new JSONObject().put("type", "game").put("from", name)
                        .put("to", other).put("msg", msg)));
            }
        }
        return out;
    }

    private static JSONObject wait(String game, boolean first) throws JSONException {
        return new JSONObject().put("type", "game_wait").put("game", game).put("first", first);
    }

    private List<Out> match(String game) throws JSONException {
        List<Out> out = new ArrayList<>();
        List<Entry> queue = waiting.get(game);
        if (queue == null || queue.size() < 2 || queue.get(0).side < 0) {
            return out;
        }
        Entry a = queue.remove(0);
        Entry b = queue.remove(0);
        String id = UUID.randomUUID().toString().substring(0, 8);
        Session s = new Session();
        s.game = game;
        s.a = a.name;
        s.b = b.name;
        sessions.put(id, s);
        out.add(new Out(a.name, start(game, id, a.side, true, b)));
        out.add(new Out(b.name, start(game, id, 1 - a.side, false, a)));
        if (queue.isEmpty()) {
            waiting.remove(game);
        } else {
            out.add(new Out(queue.get(0).name, wait(game, true)));
        }
        return out;
    }

    private static JSONObject start(String game, String id, int side, boolean first, Entry peer)
            throws JSONException {
        return new JSONObject().put("type", "game_start").put("game", game).put("session", id)
                .put("side", side).put("first", first).put("peer", peer.name)
                .put("peer_nick", peer.nick);
    }
}
