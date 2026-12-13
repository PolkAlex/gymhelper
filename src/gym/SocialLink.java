package gym;

import java.util.LinkedHashMap;
import java.util.Map;

/* Связка «тренер ↔ подопечный» [TRN-T1] (спека [TRN-S1] §7/§8 v6).
   Создаётся ТОЛЬКО кодом приглашения (§7.2; онлайн-заявки отложены).
   Анкета подопечного (§7.2а v4): имя/цель/пожелания - снимок на момент связки,
   видна только связанному тренеру (вместе с тренировками).
   Модель добра (§8 v6): подопечный по умолчанию ничего не видит из записей
   тренера (access=none); тренер даёт добро на просмотр и/или +редактирование;
   отзыв немедленный, данные не удаляются. */
public final class SocialLink {
    public static final String SOURCE_INVITE = "invite"; /* единственный путь связки (v6) */

    /* доступ подопечного к записям тренера (§8 v6) */
    public static final String ACCESS_NONE = "none";
    public static final String ACCESS_VIEW = "view";
    public static final String ACCESS_VIEW_EDIT = "view_edit";

    public long trainer;      /* Telegram/web user id тренера */
    public long student;      /* Telegram/web user id подопечного */
    public String since = ""; /* ISO-дата установки связи */
    public String source = SOURCE_INVITE;
    /* анкета подопечного (§7.2а v4) - снимок при связке; studentName - также из
       initData (для списка «Подопечные» у тренера) */
    public String studentName = "";
    public String studentGoal = "";   /* цель тренировок (до 80, обяз. в анкете) */
    public String studentHealth = ""; /* пожелания и особенности здоровья (до 300, по желанию) */
    /* модель добра §8 v6: none (по умолчанию) / view / view_edit */
    public String access = ACCESS_NONE;
    public boolean accessRequested = false; /* подопечный нажал «Запросить у тренера» */

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("trainer", trainer);
        m.put("student", student);
        m.put("since", since);
        m.put("source", source);
        if (!studentName.isEmpty()) m.put("studentName", studentName);
        if (!studentGoal.isEmpty()) m.put("studentGoal", studentGoal);
        if (!studentHealth.isEmpty()) m.put("studentHealth", studentHealth);
        m.put("access", access == null || access.isEmpty() ? ACCESS_NONE : access);
        m.put("accessRequested", accessRequested);
        return m;
    }

    public static SocialLink fromJson(Map<String, Object> m) {
        SocialLink l = new SocialLink();
        l.trainer = Json.lng(m.get("trainer"));
        l.student = Json.lng(m.get("student"));
        l.since = Json.str(m, "since") == null ? "" : Json.str(m, "since");
        String src = Json.str(m, "source");
        l.source = src == null || src.isEmpty() ? SOURCE_INVITE : src;
        l.studentName = Json.str(m, "studentName") == null ? "" : Json.str(m, "studentName");
        l.studentGoal = Json.str(m, "studentGoal") == null ? "" : Json.str(m, "studentGoal");
        l.studentHealth = Json.str(m, "studentHealth") == null ? "" : Json.str(m, "studentHealth");
        String a = Json.str(m, "access");
        /* tolerate старых гранулярных файлов: ключ access отсутствует/неизвестен → none */
        l.access = SocialLink.ACCESS_VIEW.equals(a) || SocialLink.ACCESS_VIEW_EDIT.equals(a)
            ? a : SocialLink.ACCESS_NONE;
        l.accessRequested = Boolean.TRUE.equals(m.get("accessRequested"));
        return l;
    }
}
