package gym;

import gym.web.Accounts;
import gym.web.Accounts.Result;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

/* [APP-S1] юнит-тесты собственного входа: hash/verify roundtrip, неверный пароль,
   детерминированность хеша на соли и уникальность солей, валидация логина/пароля,
   уникальность id, TTL токена (истёкший не резолвится и удаляется), logout
   (идемпотентный), rate-limit 5/мин на ip+login, сбой записи наружу ([APP-T5]:
   register/login на «мёртвом диске» → save_failed без ok+токена, откат памяти).
   Хендлеры HttpExchange не тестируются здесь (высокий уровень) — их покрывает e2e
   на стабе server-test.js. Файлы аккаунтов пишутся во временные каталоги — data/
   и прод-файлы не трогаются. Запуск: gradlew accountsTest (входит в check). */
public class AccountsTest {
    static void check(boolean b, String m) {
        if (!b) throw new AssertionError("UNIT FAIL: " + m);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("accounts-test");

        /* === 1. Регистрация + hash/verify roundtrip; токен резолвится === */
        Accounts acc = new Accounts(dir);
        Result r1 = acc.register("vasya", "supersecret1", "test");
        check(r1.ok && r1.token != null && !r1.token.isEmpty(), "register: ok + токен выдан");
        check(r1.id >= Accounts.ID_BASE && r1.id < Accounts.ID_BASE + 900_000_000L,
            "register: id в диапазоне 700000000..+9 знаков");
        Result l1 = acc.login("vasya", "supersecret1", "test");
        check(l1.ok && l1.id == r1.id, "login: верный пароль → ok, тот же id");
        Result l2 = acc.login("vasya", "wrongpassword", "test");
        check(!l2.ok && "invalid_credentials".equals(l2.error),
            "login: неверный пароль → invalid_credentials (401)");
        /* timing-equal: НЕИЗВЕСТНЫЙ логин — тот же машинный код (фиктивный PBKDF2
           с dummy-солью внутри; валидность соли проверяет статик-инициализация) */
        Result unknown = acc.login("ghost-user", "supersecret1", "test");
        check(!unknown.ok && "invalid_credentials".equals(unknown.error),
            "login: неизвестный логин → invalid_credentials, контракт не поменялся");
        check(acc.resolve(r1.token) == r1.id, "resolve: свежий токен → id");
        check(acc.resolve("no-such-token") == -1, "resolve: неизвестный токен → -1");

        /* === 2. Хеш: детерминирован на соли, соль меняет хеш; токены входов новые === */
        byte[] salt = new byte[Accounts.SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        String h1 = Accounts.hashPassword("same-pass-123", salt);
        check(h1.equals(Accounts.hashPassword("same-pass-123", salt)),
            "hashPassword: одна соль + один пароль → одинаковый hash");
        byte[] salt2 = new byte[Accounts.SALT_BYTES];
        new SecureRandom().nextBytes(salt2);
        check(!Accounts.hashPassword("same-pass-123", salt).equals(Accounts.hashPassword("same-pass-123", salt2)),
            "hashPassword: разные соли → разные hash (соль уникальна)");
        /* 5 аккаунтов с ОДНИМ паролем: каждый логинится только своим логином,
           верификация не «перетекает» (следствие случайной соли) */
        Accounts acc2 = new Accounts(Files.createTempDirectory("accounts-test2"));
        for (int i = 0; i < 5; i++) {
            check(acc2.register("user" + i, "password123", "test").ok, "register: user" + i + " создан");
        }
        for (int i = 0; i < 5; i++) {
            check(acc2.login("user" + i, "password123", "test").ok, "login: user" + i + " свой пароль");
        }
        Result again = acc2.login("user0", "password123", "t3");
        check(again.ok && !acc2.login("user0", "password123", "t2").token.equals(again.token),
            "login: каждый вход выдаёт новый токен");

        /* === 3. Персистентность: перезапуск (новый экземпляр) читает accounts.json === */
        Accounts reloaded = new Accounts(dir);
        Result rl = reloaded.login("vasya", "supersecret1", "restart");
        check(rl.ok && rl.id == r1.id, "restart: аккаунт персистентен");

        /* === 4. Валидация логина/пароля + уникальность логина === */
        check(!acc.register(null, "supersecret1", "test").ok, "register: null-логин → отказ");
        check(!acc.register("ab", "supersecret1", "test").ok, "register: логин < 3 симв. → отказ");
        check(!acc.register("a".repeat(41), "supersecret1", "test").ok, "register: логин > 40 симв. → отказ");
        check(!acc.register("bad login!", "supersecret1", "test").ok, "register: пробел/! в логине → отказ");
        check(acc.register("ok.login-1", "supersecret1", "test").ok,
            "register: a-zA-Z0-9_.- и 3..40 симв. проходят");
        check("login_taken".equals(acc.register("vasya", "supersecret1", "test").error),
            "register: существующий логин → машинный код login_taken");
        check(!acc.register("freshman", "short7", "test").ok, "register: пароль < 8 → отказ");
        check(!acc.register("freshman", "x".repeat(101), "test").ok, "register: пароль > 100 → отказ");

        /* === 5. Уникальность id === */
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < 12; i++) {
            Result r = acc.register("idcheck" + i, "password123" + i, "test");
            check(r.ok, "register: idcheck" + i + " создан");
            ids.add(r.id);
        }
        check(ids.size() == 12, "id: уникальны у всех аккаунтов");

        /* === 6. TTL токена: истёкший не резолвится и удаляется из tokens.json === */
        Path ttlDir = Files.createTempDirectory("accounts-test-ttl");
        String expired = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new SecureRandom().generateSeed(32));
        String tokensJson = "{\"tokens\":{\"" + expired + "\":{\"id\":" + r1.id + ",\"expiresAt\":"
            + (System.currentTimeMillis() - 1000) + "}}}";
        Files.writeString(ttlDir.resolve("tokens.json"), tokensJson);
        Accounts accTtl = new Accounts(ttlDir);
        check(accTtl.resolve(expired) == -1, "ttl: истёкший токен → -1");
        String after = Files.readString(ttlDir.resolve("tokens.json"));
        check(!after.contains(expired), "ttl: истёкший токен удалён из tokens.json");

        /* === 7. Logout: токен перестаёт резолвиться; повторный/чужой logout безопасен === */
        Result l3 = acc.login("vasya", "supersecret1", "test");
        check(acc.resolve(l3.token) == r1.id, "logout-претест: токен жив");
        acc.logout(l3.token);
        check(acc.resolve(l3.token) == -1, "logout: токен не резолвится");
        acc.logout(l3.token);
        acc.logout("never-existed");
        check(acc.resolve(l3.token) == -1, "logout: повторный/чужой — идемпотентно");

        /* === 8. Rate-limit: 5/мин на ip+login (скользящее окно) === */
        Result ra1 = acc.login("ratelimit", "totally-wrong", "ip42");
        check(!ra1.ok && "invalid_credentials".equals(ra1.error), "rate: 1-я попытка — обычный отказ");
        for (int i = 0; i < 4; i++) acc.login("ratelimit", "totally-wrong", "ip42");
        Result ra6 = acc.login("ratelimit", "supersecret1", "ip42");
        check(!ra6.ok && "rate_limited".equals(ra6.error),
            "rate: 6-я попытка в окне → rate_limited (даже с верным паролем)");
        Result raOtherIp = acc.login("ratelimit", "supersecret1", "ip43");
        check(!raOtherIp.ok && "invalid_credentials".equals(raOtherIp.error),
            "rate: другой ip — свой лимит (ключ ip+login)");
        Result raOtherLogin = acc.login("ratelimit2", "supersecret1", "ip42");
        check(!raOtherLogin.ok && "invalid_credentials".equals(raOtherLogin.error),
            "rate: другой логин не задет чужим лимитом (дошёл до проверки пароля)");
        Result rr1 = acc.register("ratecheck", "supersecret1", "ip77");
        check(rr1.ok, "rate: регистрация отдельного логина проходит");
        for (int i = 0; i < 4; i++) acc.register("ratecheck", "supersecret1", "ip77");
        check("rate_limited".equals(acc.register("ratecheck", "supersecret1", "ip77").error),
            "rate: register имеет свой лимит 5/мин (ключ ip+login, отдельно от login)");

        /* === 9. /api/me-хелпер и маскировка логов === */
        check("vasya".equals(acc.loginOf(r1.id)), "loginOf: id → логин");
        check(acc.loginOf(-5) == null, "loginOf: неизвестный id → null");
        check("va***".equals(Accounts.mask("vasya")), "mask: первые 2 символа + ***");
        check("***".equals(Accounts.mask(null)) && "***".equals(Accounts.mask("")),
            "mask: null/пустой → ***");

        /* === 10. [APP-T5] сбой записи accounts.json наружу: atomicWrite не глотает
           ошибку — регистрация на «мёртвом диске» (каталог = файл) отдаёт save_failed,
           не ok; откат памяти (логин не остаётся «занятым») === */
        Path ioParent = Files.createTempDirectory("accounts-test-iofail");
        Path notDir = ioParent.resolve("not-a-dir");
        Files.writeString(notDir, "файл вместо каталога — atomicWrite обязан упасть");
        Accounts broken = new Accounts(notDir);
        Result bf = broken.register("diskfail", "supersecret1", "io");
        check(!bf.ok && "save_failed".equals(bf.error),
            "iofail: регистрация с мёртвым диском → save_failed, клиент не получает ok");
        check(bf.token == null, "iofail: токен при сбое записи не выдан");
        check("save_failed".equals(broken.register("diskfail", "supersecret1", "io2").error),
            "iofail: откат памяти — логин не остался занятым после сбоя записи");
        check(!broken.login("diskfail", "supersecret1", "io").ok
                && "invalid_credentials".equals(broken.login("diskfail", "supersecret1", "io2").error),
            "iofail: несохранённый аккаунт не логинится (rollback подтверждён)");

        /* === 11. [APP-T5] сбой записи tokens.json: login живого аккаунта не выдаёт
           токен (save_failed) — клиент не получает ok по недослованному файлу === */
        Path tokDir = Files.createTempDirectory("accounts-test-tokfail");
        Accounts accTok = new Accounts(tokDir);
        check(accTok.register("tokuser", "supersecret1", "tf").ok,
            "tokfail: регистрация прошла (диск жив, токен записан)");
        Files.createDirectory(tokDir.resolve("tokens.json.tmp")); /* tmp-путь занят каталогом — writeString падает */
        Result lf = accTok.login("tokuser", "supersecret1", "tf");
        check(!lf.ok && "save_failed".equals(lf.error),
            "tokfail: сбой записи tokens.json → save_failed");
        check(lf.token == null, "tokfail: токен при сбое записи не выдан");

        System.out.println("UNIT OK");
    }
}
