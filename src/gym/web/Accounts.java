package gym.web;

import gym.Json;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/* [APP-S1] собственный вход в GymHelper вне Telegram: аккаунты (логин + пароль)
   и bearer-токены для /api/*.

   Файлы (каталог данных общий с chat_*.json, gitignored data/):
     accounts.json — {"logins": {login: {id, salt, hash, created}}}
     tokens.json   — {"tokens": {token: {id, expiresAt}}}
   Запись — атомарная (tmp + move), чтение — при старте в память, дальше
   synchronized-методы (HTTP-пул WebServer — 4 потока). Сбой записи не глотается: register/login отдают save_failed (500)
   и не выдают ok+токен по недослованному файлу ([APP-T5], ревью №3).

   Пароль НИКОГДА не хранится и не логируется: PBKDF2WithHmacSHA256, соль 16 байт
   SecureRandom, 120000 итераций, 32 байта; сравнение — MessageDigest.isEqual
   (constant-time). Токен — 32 байта SecureRandom в base64url без padding, TTL 30
   суток; logout удаляет запись; resolve проверяет срок. id — 700000000 + 9 случайных
   цифр SecureRandom, уникальный в пределах аккаунтов.

   Логи — только маскированный логин и id; токены не логируются никогда. */
public final class Accounts {
    public static final int SALT_BYTES = 16;
    public static final int HASH_BYTES = 32;
    public static final int PBKDF2_ITERATIONS = 120_000;
    public static final int TOKEN_BYTES = 32;
    public static final long TOKEN_TTL_MS = 30L * 24 * 60 * 60 * 1000;
    public static final long ID_BASE = 700_000_000L;

    private static final Pattern LOGIN = Pattern.compile("^[A-Za-z0-9_.-]{3,40}$");
    private static final int RATE_LIMIT = 5;
    private static final long RATE_WINDOW_MS = 60_000L;
    /* защитный кап числа ключей карты rate-limit (см. rateAllow) */
    private static final int RATE_MAP_CAP = 10_000;
    /* постоянная dummy-соль для timing-equal ответа на неизвестный логин
       (см. login) — 16 байт, зафиксированы константой */
    private static final byte[] DUMMY_SALT = Base64.getDecoder().decode("p6QwYcXyPZ4WmMTL1BdPzg==");

    /* машинный код ошибки наружу (JSON {ok:false,error}) */
    public static final class Result {
        public final boolean ok;
        public final String error;
        public final long id;
        public final String token;
        public final String login;

        private Result(boolean ok, String error, long id, String token, String login) {
            this.ok = ok;
            this.error = error;
            this.id = id;
            this.token = token;
            this.login = login;
        }

        public static Result fail(String code) {
            return new Result(false, code, -1, null, null);
        }

        public static Result authed(long id, String token, String login) {
            return new Result(true, null, id, token, login);
        }
    }

    private final Path dir;
    private final SecureRandom rnd = new SecureRandom();
    private final Map<String, Map<String, Object>> logins = new HashMap<>();
    private final Map<String, Map<String, Object>> tokens = new HashMap<>();
    private final Map<String, Deque<Long>> rateHits = new HashMap<>();

    public Accounts(Path dir) {
        this.dir = dir;
        load();
    }

    /* Регистрация: валидация формата → rate-limit → уникальность → создание + автологин. */
    public synchronized Result register(String login, String password, String ip) {
        if (!LOGIN.matcher(login == null ? "" : login).matches()) return Result.fail("bad_login");
        if (password == null || password.length() < 8 || password.length() > 100) return Result.fail("bad_password");
        if (!rateAllow(ip, login, "reg")) return Result.fail("rate_limited");
        if (logins.containsKey(login)) return Result.fail("login_taken");
        long id = newId();
        byte[] salt = new byte[SALT_BYTES];
        rnd.nextBytes(salt);
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("id", id);
        rec.put("salt", Base64.getEncoder().encodeToString(salt));
        rec.put("hash", hashPassword(password, salt));
        rec.put("created", System.currentTimeMillis());
        logins.put(login, rec);
        if (!saveAccounts()) {
            /* [APP-T5] диск не принял файл — аккаунта «нет»: откат памяти (логин не
               остаётся занятым), клиенту save_failed вместо ok по недослованному файлу */
            logins.remove(login);
            return Result.fail("save_failed");
        }
        String token = issueToken(id);
        if (token == null) return Result.fail("save_failed"); /* [APP-T5] tokens.json не записан */
        System.out.println("[auth] register id=" + id + " login=" + mask(login));
        return Result.authed(id, token, login);
    }

    /* Вход: формат → rate-limit → проверка пароля (constant-time) → токен.
       Для НЕИЗВЕСТНОГО логина выполняется фиктивный PBKDF2 с той же итерационной
       нагрузкой и постоянной dummy-солью (константа, один раз в static init) —
       время ответа не отличается от проверки существующего логина, иначе по
       таймингу перебором отличимы живые логины [APP-S1 ревью]. Результат
       фиктивного расчёта выбрасывается, ответ прежний invalid_credentials. */
    public synchronized Result login(String login, String password, String ip) {
        if (!LOGIN.matcher(login == null ? "" : login).matches()) return Result.fail("bad_login");
        if (password == null || password.isEmpty()) return Result.fail("bad_password");
        if (!rateAllow(ip, login, "log")) return Result.fail("rate_limited");
        Map<String, Object> rec = logins.get(login);
        if (rec == null) {
            pbkdf2(password, DUMMY_SALT);
            return Result.fail("invalid_credentials");
        }
        byte[] salt;
        byte[] expected;
        try {
            salt = Base64.getDecoder().decode((String) rec.get("salt"));
            expected = Base64.getDecoder().decode((String) rec.get("hash"));
        } catch (IllegalArgumentException e) {
            return Result.fail("invalid_credentials");
        }
        byte[] actual = pbkdf2(password, salt);
        if (!MessageDigest.isEqual(actual, expected)) return Result.fail("invalid_credentials");
        long id = Json.lng(rec.get("id"));
        String token = issueToken(id);
        if (token == null) return Result.fail("save_failed"); /* [APP-T5] tokens.json не записан */
        System.out.println("[auth] login id=" + id + " login=" + mask(login));
        return Result.authed(id, token, login);
    }

    /* Выход: запись токена удаляется; несуществующий/чужой токен — тоже ok (идемпотентно,
       ничего не раскрываем). */
    public synchronized Result logout(String token) {
        if (token != null && !token.isEmpty()) {
            Map<String, Object> t = tokens.remove(token);
            if (t != null) {
                saveTokens();
                System.out.println("[auth] logout id=" + Json.lng(t.get("id")));
            }
        }
        return Result.authed(-1, null, null);
    }

    /* Bearer → id (>0), иначе 0/-1: протухший токен удаляется (одноразовая уборка). */
    public synchronized long resolve(String token) {
        if (token == null || token.isEmpty()) return -1;
        Map<String, Object> t = tokens.get(token);
        if (t == null) return -1;
        long expiresAt = Json.lng(t.get("expiresAt"));
        if (expiresAt > 0 && expiresAt <= System.currentTimeMillis()) {
            tokens.remove(token);
            saveTokens();
            return -1;
        }
        return Json.lng(t.get("id"));
    }

    /* /api/me: логин по id (аккаунтов немного, скан безопасен). null — не найден. */
    public synchronized String loginOf(long id) {
        for (Map.Entry<String, Map<String, Object>> e : logins.entrySet()) {
            if (Json.lng(e.getValue().get("id")) == id) return e.getKey();
        }
        return null;
    }

    /* ---------- internals ---------- */

    /* слайд-окно 60с, ключ scope|ip|login (у register и login свои бюджеты 5/мин,
        чтобы registration не съедала попытки логина; логин в нижнем регистре —
        регистр не обход лимит).
        Гигиена карты [APP-S1 ревью]: опустошившиеся окна не хранятся (спам рандомными
        логинами/ip не растит heap); защитный кап RATE_MAP_CAP — при превышении полная
        чистка просроченных записей, а если всё ещё больше — clear() карты (разовый
        сброс лимитов: безопаснее утечки, окно всего 60с — злоумышленник ничего не
        выигрывает, честный пользователь лимит не заметит) */
    private boolean rateAllow(String ip, String login, String scope) {
        long now = System.currentTimeMillis();
        String key = scope + "|" + (ip == null ? "?" : ip) + "|" + (login == null ? "" : login.toLowerCase(Locale.ROOT));
        Deque<Long> q = rateHits.get(key);
        if (q == null) {
            if (rateHits.size() >= RATE_MAP_CAP) purgeRateHits(now);
            if (rateHits.size() >= RATE_MAP_CAP) {
                /* кап не снялся полной чисткой (heap-атака живыми ключами) — обнуляем */
                rateHits.clear();
            }
            q = new ArrayDeque<>();
        }
        while (!q.isEmpty() && q.peekFirst() <= now - RATE_WINDOW_MS) q.pollFirst();
        if (q.isEmpty()) {
            /* окно опустело — ключ из карты убираем; актуальный deque вернётся put-ом ниже */
            rateHits.remove(key);
            q = new ArrayDeque<>();
        }
        if (q.size() >= RATE_LIMIT) return false;
        q.addLast(now);
        rateHits.put(key, q);
        return true;
    }

    /* полная чистка просроченных записей карты rate-limit */
    private void purgeRateHits(long now) {
        for (Map.Entry<String, Deque<Long>> e : rateHits.entrySet()) {
            Deque<Long> q = e.getValue();
            while (!q.isEmpty() && q.peekFirst() <= now - RATE_WINDOW_MS) q.pollFirst();
            if (q.isEmpty()) e.setValue(null); /* null-значения вычищаются ниже */
        }
        rateHits.values().removeIf(java.util.Objects::isNull);
    }

    private long newId() {
        for (int i = 0; i < 100; i++) {
            long id = ID_BASE + rnd.nextInt(900_000_000);
            boolean taken = false;
            for (Map<String, Object> rec : logins.values()) {
                if (Json.lng(rec.get("id")) == id) {
                    taken = true;
                    break;
                }
            }
            if (!taken) return id;
        }
        /* вероятность коллизии на 100 попытках пренебрежима; страховка без случайности */
        return ID_BASE + logins.size() + 1;
    }

    /* null — сбой записи tokens.json: токен не выдаётся ([APP-T5] — иначе клиент
       получил бы «рабочий» токен, которого нет на диске и который умрёт при рестарте) */
    private String issueToken(long id) {
        byte[] b = new byte[TOKEN_BYTES];
        rnd.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("id", id);
        rec.put("expiresAt", System.currentTimeMillis() + TOKEN_TTL_MS);
        tokens.put(token, rec);
        if (!saveTokens()) {
            tokens.remove(token); /* память = диск: несохранённого токена нет */
            return null;
        }
        return token;
    }

    public static String hashPassword(String password, byte[] salt) {
        return Base64.getEncoder().encodeToString(pbkdf2(password, salt));
    }

    private static byte[] pbkdf2(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, HASH_BYTES * 8);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("pbkdf2 failed", e);
        }
    }

    /* маска логина для логов: первые 2 символа + *** (пароли и токены не логируются) */
    public static String mask(String login) {
        if (login == null || login.isEmpty()) return "***";
        return login.substring(0, Math.min(2, login.length())) + "***";
    }

    private void load() {
        try {
            Path f = dir.resolve("accounts.json");
            if (Files.exists(f)) {
                Map<String, Object> m = Json.map(Json.parse(Files.readString(f, StandardCharsets.UTF_8)));
                Map<String, Object> l = Json.map(m.get("logins"));
                if (l != null) for (Map.Entry<String, Object> e : l.entrySet()) {
                    Map<String, Object> rec = Json.map(e.getValue());
                    if (rec != null) logins.put(e.getKey(), rec);
                }
            }
            Path tf = dir.resolve("tokens.json");
            if (Files.exists(tf)) {
                Map<String, Object> m = Json.map(Json.parse(Files.readString(tf, StandardCharsets.UTF_8)));
                Map<String, Object> t = Json.map(m.get("tokens"));
                if (t != null) for (Map.Entry<String, Object> e : t.entrySet()) {
                    Map<String, Object> rec = Json.map(e.getValue());
                    if (rec != null) tokens.put(e.getKey(), rec);
                }
            }
        } catch (Exception e) {
            System.out.println("[warn] accounts load: " + e.getMessage());
        }
    }

    private synchronized boolean saveAccounts() {
        return atomicWrite(dir.resolve("accounts.json"), Json.write(Map.of("logins", logins)));
    }

    private synchronized boolean saveTokens() {
        /* результат игнорируется в logout/resolve осознанно: удаление из памяти —
           живое отключение токена, лаг диска (до следующей успешной записи) логируется
           внутри atomicWrite; наружу сбой важен только для register/login [APP-T5] */
        return atomicWrite(dir.resolve("tokens.json"), Json.write(Map.of("tokens", tokens)));
    }

    /* атомарная запись: tmp рядом + move (ATOMIC_MOVE, fallback на обычный move).
       false — сбой записи (диск/путь): вызывающий код обязан НЕ отдавать клиенту
       ok по недослованному файлу ([APP-T5], ревью №3) */
    private boolean atomicWrite(Path file, String json) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(dir);
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            System.out.println("[warn] accounts save: " + e.getMessage());
            return false;
        }
    }
}
