package gym;

import java.util.List;

/* Хранилище соцслоя «Тренер» [TRN-T1] (спека [TRN-S1] docs/spec-trn-s1-trainer.md §4):
   единый файл data/social.json — в chat_<id>.json соцданные жить не могут (файл одного
   пользователя не содержит чужих данных, §4.1). Один экземпляр на процесс, владелец —
   Storage (storage.social()); состояние держится в памяти (§4.3 — при 6 пользователях
   этого достаточно), чтение — ленивое при первом доступе, запись — полная перезапись
   через Storage (бэкап ПЕРЕД перезаписью и ротация, как у чат-файлов).
   Право на забвение (152-ФЗ, §4.1/§13.3): deleteUser() вычищает все соцданные
   пользователя при /delete_my_data; social.json глобальный — tombstone не нужен.
   18+ для соцфункций решено владельцем 12.11 (№12) — замок в приложении/боте [TRN-T2],
   в схеме хранилища не требуется (возраст вычисляется из даты рождения GymData). */
public final class SocialStore {
    /* версия формата social.json; чтение более старых файлов — толерантное
       (опциональные поля), незнакомые ключи не валит. v2: гранулярные гранты
       заменены моделью добра (§8 v6), статусы верификации удалены (§5.3 v4) */
    public static final int FORMAT_VER = 2;
    /* доступ подопечного к записям тренера (§8 v6) — константы SocialLink.ACCESS_* */

    private final Storage storage;
    private SocialData data;
    private boolean loaded;

    SocialStore(Storage storage) {
        this.storage = storage;
    }

    /* текущее состояние соцслоя (ленивая загрузка; отсутствующий/старый/битый файл → пустое) */
    public synchronized SocialData get() {
        if (!loaded) {
            String json = storage.loadSocialJson();
            try {
                data = json == null || json.isBlank()
                    ? new SocialData()
                    : SocialData.fromJson(Json.map(Json.parse(json)));
            } catch (Exception e) {
                /* битый файл не валит бот/сервер: начинаем с пустого;
                   прежнее содержимое уйдёт в бэкап при первой перезаписи */
                System.out.println("[warn] social load: " + e.getMessage());
                data = new SocialData();
            }
            loaded = true;
        }
        return data;
    }

    /* полная перезапись social.json (Storage делает бэкап прежнего содержимого) */
    public synchronized void save() {
        storage.saveSocialJson(Json.write(get().toJson()));
    }

    /* [TRN-T1] право на забвение (§4.1): /delete_my_data удаляет ВСЕ соцданные
       пользователя — карточку тренера, связки с его участием (доступ умирает
       вместе со связкой, §8), коды приглашений, жалобы; у контрагентов связка
       исчезает без следов. */
    public synchronized void deleteUser(long userId) {
        SocialData d = get();
        d.trainers.remove(userId);
        d.links.removeIf(l -> l.trainer == userId || l.student == userId);
        d.invites.removeIf(i -> i.trainer == userId);
        d.reports.removeIf(r -> r.by == userId || r.about == userId);
        save();
    }
}
