package gym;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/* Содержимое data/social.json [TRN-T1] (спека [TRN-S1] §4.1, v6): карточки тренеров,
   связи (с моделью добра §8), коды приглашений, жалобы. Ключ trainers - Telegram/web
   user id (не chat_id, §4.1). Онлайн-заявки (requests) и гранулярные гранты
   (grantLog) отложены/заменены моделью добра (решения владельца 12.12/13.12) -
   при чтении старых файлов эти ключи игнорируются без падения. */
public final class SocialData {
    public int ver = SocialStore.FORMAT_VER;
    public final Map<Long, TrainerCard> trainers = new LinkedHashMap<>();
    public final List<SocialLink> links = new ArrayList<>();
    public final List<SocialInvite> invites = new ArrayList<>();
    public final List<SocialReport> reports = new ArrayList<>();

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        /* на диске всегда АКТУАЛЬНАЯ версия формата (fromJson читает старые вер-сии) */
        m.put("ver", SocialStore.FORMAT_VER);
        Map<String, Object> tr = new LinkedHashMap<>();
        for (Map.Entry<Long, TrainerCard> e : trainers.entrySet()) {
            tr.put(String.valueOf(e.getKey()), e.getValue().toMap());
        }
        m.put("trainers", tr);
        List<Object> ls = new ArrayList<>();
        for (SocialLink l : links) ls.add(l.toJson());
        m.put("links", ls);
        List<Object> inv = new ArrayList<>();
        for (SocialInvite i : invites) inv.add(i.toJson());
        m.put("invites", inv);
        List<Object> rp = new ArrayList<>();
        for (SocialReport r : reports) rp.add(r.toJson());
        m.put("reports", rp);
        return m;
    }

    public static SocialData fromJson(Map<String, Object> m) {
        SocialData d = new SocialData();
        d.ver = (int) Json.lng(m.get("ver"));
        Map<String, Object> tr = Json.map(m.get("trainers"));
        if (tr != null) {
            for (Map.Entry<String, Object> e : tr.entrySet()) {
                Map<String, Object> c = Json.map(e.getValue());
                if (c == null) continue;
                try {
                    d.trainers.put(Long.parseLong(e.getKey()), TrainerCard.fromJson(c));
                } catch (NumberFormatException nfe) {
                    System.out.println("[warn] social trainers: skip key " + e.getKey());
                }
            }
        }
        Object ls = m.get("links");
        if (ls instanceof List<?> ll) {
            for (Object o : ll) {
                Map<String, Object> lm = Json.map(o);
                if (lm != null) d.links.add(SocialLink.fromJson(lm));
            }
        }
        Object inv = m.get("invites");
        if (inv instanceof List<?> il) {
            for (Object o : il) {
                Map<String, Object> im = Json.map(o);
                if (im != null) d.invites.add(SocialInvite.fromJson(im));
            }
        }
        Object rp = m.get("reports");
        if (rp instanceof List<?> rl) {
            for (Object o : rl) {
                Map<String, Object> rm = Json.map(o);
                if (rm != null) d.reports.add(SocialReport.fromJson(rm));
            }
        }
        /* старые ключи requests/grantLog (до v6) читаются, но не переносятся:
           онлайн-заявки отложены (v2), гранулярные гранты заменены моделью добра (v6) */
        return d;
    }

    /* связь между двумя пользователями (любой порядок), null — нет */
    public SocialLink linkBetween(long a, long b) {
        for (SocialLink l : links) {
            if ((l.trainer == a && l.student == b) || (l.trainer == b && l.student == a)) return l;
        }
        return null;
    }

    /* активный код приглашения пользователя (один — новый гасит старый, §7.2) */
    public SocialInvite inviteOf(long userId) {
        return invites.stream().filter(i -> i.trainer == userId).findFirst().orElse(null);
    }

    /* сколько подопечных у тренера (§9.1 список; warning при выключении режима) */
    public int studentCount(long trainerId) {
        int n = 0;
        for (SocialLink l : links) {
            if (l.trainer == trainerId) n++;
        }
        return n;
    }

    /* есть ли у пользователя активный тренер (§7.4: один активный тренер в MVP) */
    public boolean hasTrainer(long studentId) {
        return links.stream().anyMatch(l -> l.student == studentId);
    }

    /* имя тренера: из карточки; карточки нет — «Тренер» */
    public static String trainerNameOf(SocialData d, long trainerId) {
        TrainerCard c = d.trainers.get(trainerId);
        return c == null || c.displayName.isEmpty() ? "Тренер" : c.displayName;
    }
}
