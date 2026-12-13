package gym;

import java.util.LinkedHashMap;
import java.util.Map;

/* Карточка тренера [TRN-T1] (спека [TRN-S1] §5.2 v4 — упрощена решением владельца
   13.12: «тренер без биографии, карточка активна сразу»). Хранится в data/social.json
   (§4.1); ключ trainers - Telegram/web user id. Состав v4: имя/специализация/о себе.
   Верификации НЕТ (§5.3 v4): карточка активна сразу после включения тогла, одна
   кнопка «Сохранить»; hidden - режим «Я тренер» выключен (§5.4: связи сохраняются). */
public final class TrainerCard {
    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_HIDDEN = "hidden";

    /* лимиты полей v4 (§5.2): фиксированный состав - имя/специализация/о себе */
    public static final int MAX_NAME = 40;
    public static final int MAX_SPEC = 60;
    public static final int MAX_BIO = 300;

    public String displayName = "";
    public String spec = "";   /* специализация одной строкой (до 60) */
    public String bio = "";    /* о себе (до 300) */
    /* [TRN-T4, решение №5] username тренера - снимок из initData при сохранении
       карточки (контакт подопечному раскрывается только после связки) */
    public String tgUsername = "";
    public String photoUrl = ""; /* только из подписанного initData (user.photo_url) */
    /* server-owned: режим «Я тренер» вкл/выкл; карточка активна сразу (§5.3 v4) */
    public String status = STATUS_ACTIVE;
    public String updatedAt = "";

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("displayName", displayName);
        m.put("spec", spec);
        m.put("bio", bio);
        if (!tgUsername.isEmpty()) m.put("tgUsername", tgUsername);
        if (!photoUrl.isEmpty()) m.put("photoUrl", photoUrl);
        m.put("status", status);
        m.put("updatedAt", updatedAt);
        return m;
    }

    public static TrainerCard fromJson(Map<String, Object> m) {
        TrainerCard c = new TrainerCard();
        c.displayName = Json.str(m, "displayName") == null ? "" : Json.str(m, "displayName");
        c.spec = Json.str(m, "spec") == null ? "" : Json.str(m, "spec");
        c.bio = Json.str(m, "bio") == null ? "" : Json.str(m, "bio");
        c.tgUsername = Json.str(m, "tgUsername") == null ? "" : Json.str(m, "tgUsername");
        c.photoUrl = Json.str(m, "photoUrl") == null ? "" : Json.str(m, "photoUrl");
        String st = Json.str(m, "status");
        /* v6: статусов верификации больше нет - старые pending/verified/rejected/draft
           читаются как active (карточка активна сразу, §5.3 v4); hidden сохраняется */
        c.status = TrainerCard.STATUS_HIDDEN.equals(st) ? STATUS_HIDDEN : STATUS_ACTIVE;
        c.updatedAt = Json.str(m, "updatedAt") == null ? "" : Json.str(m, "updatedAt");
        return c;
    }

    /* полная копия (путь «только режим» в /api/social/card не теряет контент) */
    public static TrainerCard copyOf(TrainerCard prev) {
        TrainerCard c = new TrainerCard();
        if (prev == null) return c;
        c.displayName = prev.displayName;
        c.spec = prev.spec;
        c.bio = prev.bio;
        c.tgUsername = prev.tgUsername;
        c.photoUrl = prev.photoUrl;
        c.status = prev.status;
        c.updatedAt = prev.updatedAt;
        return c;
    }
}
