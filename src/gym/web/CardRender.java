package gym.web;

import gym.ExerciseEntry;
import gym.GymData;
import gym.Records;
import gym.SetEntry;
import gym.Workout;

import javax.imageio.ImageIO;
import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * [UX-S16] серверный рендер PNG-постера тренировки 1080×1920 (Amber Glass);
 * [UX-T61] постер v3 — тела с подсветкой мышц: пара front+back (ассет карты
 * мышц [FIT-S2]) — главный визуальный центр справа, слева столбик пилюль
 * статистики, чипы групп под телами, «РЕКОРД!» — компактная плашка, строки
 * «имя · N подх. · тоннаж» — сколько влезает (динамический подсчёт §4.1
 * спеки docs/spec-ux-t60-poster-v3.md, ред. 4). Доставка/антиспам/caption/
 * формулы чисел — v2 без изменений. Headless Java 2D, шрифты — только
 * bundled DejaVu (classpath-ресурс gym/web/fonts/; fallback файловая система
 * src/gym/web/fonts/ для точечной компиляции), системные шрифты ОС не
 * используются (урок POC: Docker). Имя пользователя не показывается.
 * Тела — векторный Path2D из ресурса gym/web/bodymap-paths.txt (§6 спеки):
 * SVG geometry: muscle-graph (MIT, lilbuda) ← react-muscle-highlighter
 * (MIT, soroojshehryar) — атрибуция обязательна, см. шапку ресурса и
 * docs/spec-fit-s2-muscle-map.md §6.7.
 */
public final class CardRender {
    private static final int W = 1080;
    private static final int H = 1920;
    private static final int MARGIN = 72;
    private static final int CARD_W = 936; /* W - MARGIN*2 */
    private static final int REC_INSET = 36; /* отступ текста в плашке/строках справа */

    /* композиция v3 (§4 ред. 4, координаты спеки) */
    private static final int DATE_BASELINE = 104;
    private static final int ACCENT_Y = 168; /* линия (72,168)→(200,168), толщина 4 */
    private static final int PILL_W = 170;
    private static final int PILL_H = 72;
    private static final int[] PILL_Y = {416, 508, 600, 692};
    private static final int BODY_Y = 230;
    private static final int BODY_H = 720;
    private static final int BODY_X = 270; /* пара тел от пилюль 72..242 + зазор 28 */
    private static final int BODY_GAP = 20;
    private static final int CHIPS_TOP = 1000;
    private static final int CHIPS_MAX_W = 1020; /* x 30..1050 */
    private static final int CHIPS_LINE_H = 34; /* низ строк 1032/1066 */
    private static final int REC_Y = 1080;
    private static final int REC_H = 110; /* значение в 2 строки → 150 ([UX-B19]) */
    private static final int REC_H_TWO = 150;
    private static final int ROW_H = 84;
    private static final int ROW_STEP = 104;
    private static final int ROW_INSET_L = 28; /* имя строки от x=100 */
    /* динамический подсчёт строк (§4.1, ред. 4) */
    private static final int BOTTOM = 1774; /* футер top 1790 − зазор 16 */
    private static final int MORE_RESERVE = 52; /* резерв под «+ K ещё» */
    private static final int FOOTER_BASELINE = 1818;

    /* Палитра «Amber Glass» (§3 — токены v2) */
    private static final Color BG_TOP = new Color(0x14, 0x10, 0x0C);
    private static final Color BG_BOTTOM = new Color(0x24, 0x1A, 0x10);
    private static final Color ACCENT = new Color(0xF5, 0xB9, 0x42);
    private static final Color TEXT_MAIN = new Color(0xF2, 0xEA, 0xDD);
    private static final Color TEXT_MUTED = new Color(0xB8, 0xA8, 0x8F);
    private static final Color CARD_FILL = new Color(0xFF, 0xF6, 0xE5, 18);
    private static final Color CARD_FILL_HI = new Color(0xF5, 0xB9, 0x42, 28);

    /* цвета тел (§4.2 — токены тёмной темы web/style.css; обводки ×1.67 под 720px) */
    private static final Color SIL_FILL = new Color(255, 255, 255, 28);   /* rgba(255,255,255,.11) */
    private static final Color SIL_BD = new Color(255, 255, 255, 41);     /* .16 */
    private static final Color IDLE_FILL = new Color(255, 255, 255, 13);  /* .05 «рельеф» */
    private static final Color IDLE_BD = new Color(255, 255, 255, 28);    /* .11 */
    private static final Color LVL1_FILL = new Color(255, 194, 32, 66);   /* rgba(255,194,32,.26) */
    private static final Color LVL1_BD = new Color(255, 194, 32, 77);     /* .30 */
    private static final Color LVL2_FILL = new Color(255, 194, 32, 133);  /* .52 */
    private static final Color LVL2_BD = new Color(255, 194, 32, 115);    /* .45 */
    private static final Color LVL3_FILL = new Color(255, 194, 32, 204);  /* .80 */
    private static final Color LVL3_BD = new Color(255, 194, 32, 166);    /* .65 */

    private CardRender() {
    }

    /* ---------- рендер ---------- */

    /* PNG-байты постера завершённой тренировки. data — полный файл владельца
       (нужен для базы рекорда, «своих» упражнений и пола профиля).
       IllegalArgumentException — делиться нечем (0 упражнений с подходами;
       вызывающий проверяет это раньше). */
    public static byte[] render(GymData data, Workout w) throws IOException, java.awt.FontFormatException {
        List<ExerciseEntry> exs = w.exercises.stream().filter(e -> !e.sets.isEmpty()).toList();
        if (exs.isEmpty()) throw new IllegalArgumentException("нет упражнений для постера");

        /* рекорд (§4 №6, правила v2 §5.3): весовой приоритетен, без него — объём повторений */
        String recLine = recordLine(data, w, exs);

        /* уровни подсветки (§5.1 — порт workoutMuscleMap) и чипы легенды (§5.6):
           телам — уровни, чипам — подходы групп (число = подходы, §5.6) */
        Map<String, Integer> levels = MuscleCatalog.levels(w, data);
        List<Chip> chips = legendChips(MuscleCatalog.setsMap(w, data), levels);

        /* пилюли статистики (§5.3, формулы SharePage — консистентность v2 §8) */
        long volume = Math.round(SharePage.volumeOf(w));
        String[][] pills = {
            volume > 0
                ? new String[]{SharePage.fmtNum(volume) + " кг", "объём"}
                : new String[]{SharePage.fmtNum(SharePage.totalReps(w)), "повторений"},
            new String[]{SharePage.fmtNum(exs.size()), exWord(exs.size())},
            new String[]{SharePage.fmtNum(SharePage.setsTotal(w)), SharePage.setsWord(SharePage.setsTotal(w))},
            new String[]{durationCompact(SharePage.durationMin(w)), "длительность"},
        };

        Font sans = loadFont("DejaVuSans.ttf");
        Font bold = loadFont("DejaVuSans-Bold.ttf");

        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

            /* фон: вертикальный градиент + мягкое янтарное свечение у верхнего правого угла (v2) */
            g.setPaint(new java.awt.GradientPaint(0, 0, BG_TOP, 0, H, BG_BOTTOM));
            g.fillRect(0, 0, W, H);
            for (int i = 5; i >= 1; i--) {
                int r = 140 + i * 130;
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.020f));
                g.setColor(ACCENT);
                g.fillOval(W - r / 2, -r / 3, r, r);
            }
            g.setComposite(AlphaComposite.SrcOver);

            /* 1 · дата-шапка — строго из w.date (урок UX-B14); Bold 44, baseline 104 */
            g.setColor(TEXT_MAIN);
            g.setFont(bold.deriveFont(44f));
            g.drawString(russianDate(w.date), MARGIN, DATE_BASELINE);

            /* 2 · акцентная линия (72,168)→(200,168), 4px */
            g.setColor(ACCENT);
            g.setStroke(new BasicStroke(4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawLine(MARGIN, ACCENT_Y, MARGIN + 128, ACCENT_Y);

            /* 3 · пилюли статистики слева (§4 №3): значение Bold 26 accent, подпись Regular 18 muted */
            for (int i = 0; i < pills.length; i++) {
                int y = PILL_Y[i];
                capsule(g, MARGIN, y, PILL_W, PILL_H);
                g.setColor(ACCENT);
                g.setFont(bold.deriveFont(26f));
                g.drawString(pills[i][0], MARGIN + 20, y + 30);
                g.setColor(TEXT_MUTED);
                g.setFont(sans.deriveFont(18f));
                g.drawString(pills[i][1], MARGIN + 20, y + 56);
            }

            /* 4 · тела (§4 №4, §6): front+back 720px от x=270, пол — из профиля (§5.4);
               пустая карта → «рельеф» без подсветки (§7) */
            drawBodies(g, data, levels);

            /* 5 · чипы легенды (§4 №5, §5.6) или подпись пустой карты (§7) */
            FontMetrics cfm = g.getFontMetrics(sans.deriveFont(26f));
            int chipLines;
            if (chips.isEmpty()) {
                g.setColor(TEXT_MUTED);
                g.setFont(sans.deriveFont(26f));
                String note = "Группы мышц не указаны";
                g.drawString(note, (W - cfm.stringWidth(note)) / 2f, CHIPS_TOP + 24);
                chipLines = 1;
            } else {
                chipLines = drawChips(g, cfm, chips);
            }

            /* 6 · плашка «РЕКОРД!» (§4 №6): 110px, значение в 2 строки → 150 ([UX-B19]) */
            int recLines = 0;
            if (recLine != null) {
                g.setFont(bold.deriveFont(36f));
                FontMetrics rfm = g.getFontMetrics();
                String[] rec = wrapRecTitle(rfm, recLine, CARD_W - REC_INSET - REC_INSET);
                recLines = rec.length;
                int recH = recLines == 2 ? REC_H_TWO : REC_H;
                roundCard(g, MARGIN, REC_Y, CARD_W, recH, CARD_FILL_HI, ACCENT, 12);
                g.setColor(ACCENT);
                g.setFont(bold.deriveFont(26f));
                g.drawString("РЕКОРД!", MARGIN + REC_INSET, REC_Y + 38);
                g.setColor(TEXT_MAIN);
                g.setFont(bold.deriveFont(36f));
                g.drawString(rec[0], MARGIN + REC_INSET, REC_Y + 84);
                if (recLines == 2) g.drawString(rec[1], MARGIN + REC_INSET, REC_Y + 126);
            }

            int anchor = anchorBottom(chipLines, recLines);

            /* 7 · метка «УПРАЖНЕНИЯ» (§4 №7): baseline = anchorBottom + 40, трекинг ~2px */
            g.setColor(TEXT_MUTED);
            g.setFont(bold.deriveFont(22f));
            drawTracked(g, "УПРАЖНЕНИЯ", MARGIN, anchor + 40, 2f);

            /* 8 · строки упражнений (§4 №8, §5.5): «имя · N подх. · тоннаж»,
               число строк — динамическое (§4.1 ред. 4) */
            int[] layout = rowsLayout(anchor, exs.size());
            int rowsY = layout[0];
            int shown = layout[1];
            int rightEnd = MARGIN + CARD_W - REC_INSET; /* 972 */
            for (int i = 0; i < shown; i++) {
                ExerciseEntry e = exs.get(i);
                int y = rowsY + i * ROW_STEP;
                roundCard(g, MARGIN, y, CARD_W, ROW_H, CARD_FILL, null, 12);
                /* правая часть приоритетна: не сжимается, усекается только имя (§6.3 v2) */
                String right = rowRight(e);
                g.setFont(sans.deriveFont(28f));
                FontMetrics vfm = g.getFontMetrics();
                int rightW = vfm.stringWidth(right);
                g.setColor(TEXT_MUTED);
                g.drawString(right, rightEnd - rightW, y + 51);
                g.setFont(sans.deriveFont(32f));
                FontMetrics nfm = g.getFontMetrics();
                int avail = rightEnd - rightW - 20 - (MARGIN + ROW_INSET_L);
                g.setColor(TEXT_MAIN);
                g.drawString(truncateName(nfm, e.name, avail), MARGIN + ROW_INSET_L, y + 52);
            }

            /* 9 · «+ K ещё» (§4 №9) — только когда упражнения не поместились все */
            int hidden = exs.size() - shown;
            if (hidden > 0) {
                g.setColor(TEXT_MUTED);
                g.setFont(sans.deriveFont(24f));
                int lastBottom = rowsY + (shown - 1) * ROW_STEP + ROW_H;
                g.drawString("+ " + hidden + " ещё", MARGIN, lastBottom + 44);
            }

            /* 10 · футер — v2 без изменений */
            g.setColor(TEXT_MUTED);
            g.setFont(sans.deriveFont(30f));
            String footer = "GymHelper — дневник тренировок";
            FontMetrics ffm = g.getFontMetrics();
            g.drawString(footer, (W - ffm.stringWidth(footer)) / 2f, FOOTER_BASELINE);
        } finally {
            g.dispose();
        }

        ByteArrayOutputStream buf = new ByteArrayOutputStream(256 * 1024);
        ImageIO.write(img, "png", buf);
        return buf.toByteArray();
    }

    /* ---------- модель: легенда, строки, рекорд (§5.5–§5.6, v2 §5.3) ---------- */

    /* чип легенды: точка цвета ступени + имя группы + число подходов (§5.6) */
    private static final class Chip {
        final String title;
        final String num;
        final Color dot;

        Chip(String title, String num, Color dot) {
            this.title = title;
            this.num = num;
            this.dot = dot;
        }
    }

    /* легенда: сортировка подходы ↓, имя группы ↑ (§5.6 — как в приложении);
       число чипа = подходы группы, точка — цвет ступени (levels) */
    private static List<Chip> legendChips(Map<String, Integer> sets, Map<String, Integer> levels) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>(sets.entrySet());
        es.sort((a, b) -> {
            int bySets = Integer.compare(b.getValue(), a.getValue());
            if (bySets != 0) return bySets;
            return MuscleCatalog.groupTitle(a.getKey()).compareTo(MuscleCatalog.groupTitle(b.getKey()));
        });
        List<Chip> out = new ArrayList<>(es.size());
        for (Map.Entry<String, Integer> en : es) {
            int lvl = levels.getOrDefault(en.getKey(), 0);
            Color dot = lvl >= 3 ? LVL3_FILL : (lvl == 2 ? LVL2_FILL : LVL1_FILL);
            out.add(new Chip(MuscleCatalog.groupTitle(en.getKey()), SharePage.fmtNum(en.getValue()), dot));
        }
        return out;
    }

    /* правая часть строки «N подх. · тоннаж» (§5.5): подходы = Σ max(s.sets,0) по
       блокам упражнения, тоннаж = Σ avgWeight × max(s.sets,0) × repsAvg; T = 0
       (безвесовое) → «N повт.», повторы = Σ подходы × repsAvg. Σ подходов строк
       = подходы в пилюле, Σ тоннажей = объёму (правило честности v2 §8):
       суммы считаются по тем же слагаемым, что SharePage.volumeOf/setsTotal */
    private static String rowRight(ExerciseEntry e) {
        int sets = 0;
        double ton = 0;
        int reps = 0;
        for (SetEntry s : e.sets) {
            int st = Math.max(s.sets, 0);
            sets += st;
            ton += Records.avgWeight(s.weight) * st * Records.repsAvg(s.reps);
            reps += st * Records.repsAvg(s.reps);
        }
        return sets + " подх. · " + (ton > 0
            ? SharePage.fmtNum(Math.round(ton)) + " кг"
            : SharePage.fmtNum(reps) + " повт.");
    }

    /* якорь низа контента над списком (§4.1): чипы 1/2 строки (низ 1032/1066),
       плашка рекорда при 1/2 строках значения поднимает его до 1190/1230.
       public — дрифт-гард сетки в GymContractTest (default-пакет) */
    public static int anchorBottom(int chipLines, int recLines) {
        int a = chipLines >= 2 ? 1066 : 1032;
        if (recLines >= 2) a = Math.max(a, 1230);
        else if (recLines == 1) a = Math.max(a, 1190);
        return a;
    }

    /* динамический подсчёт строк «сколько влезает» (§4.1 ред. 4): рисуем, пока
       помещается между якорем и BOTTOM; «+ K ещё» — только при hidden > 0;
       гарантия ≥2 строк (требование владельца; в сетке ред. 3 минимум = 4).
       Возвращает {rowsY, n}. public — сетка §4.1 в GymContractTest */
    public static int[] rowsLayout(int anchor, int total) {
        int rowsY = anchor + 66;
        int nFull = (BOTTOM - rowsY - ROW_H) / ROW_STEP + 1;
        int n = total <= nFull ? total : Math.max(2, (BOTTOM - MORE_RESERVE - rowsY - ROW_H) / ROW_STEP + 1);
        return new int[]{rowsY, Math.min(n, total)};
    }

    /* строка карточки «РЕКОРД!» («Жим лёжа — 100 кг × 5» / «Подтягивания — 38 повторений»),
       null — рекорда нет (карточка не рисуется). Весовой рекорд приоритетен над
       объёмным (§6.9 v2). */
    private static String recordLine(GymData data, Workout w, List<ExerciseEntry> exs) {
        double maxW = 0;
        String maxEx = null;
        SetEntry maxSet = null;
        for (ExerciseEntry e : exs) {
            for (SetEntry s : e.sets) {
                double v = Records.avgWeight(s.weight);
                if (v > maxW) {
                    maxW = v;
                    maxEx = e.name;
                    maxSet = s;
                }
            }
        }
        if (maxW > 0 && maxEx != null && SharePage.isRealWeightRecord(data, w, maxEx, maxW)) {
            return maxEx + " — " + weightAvgText(maxW) + " кг × " + repsText(maxSet);
        }
        /* объёмный рекорд повторений: безвесовые упражнения, суммарный объём за тренировку
           строго больше максимального суммарного объёма прошлых тренировок (база непуста) */
        int idx = data.workouts.indexOf(w);
        if (idx < 0) return null;
        for (ExerciseEntry e : exs) {
            if (hasWeight(e)) continue;
            String nl = e.name.toLowerCase();
            int vol = volumeOfName(w, nl);
            if (vol <= 0) continue;
            int baseVol = 0;
            boolean baseHas = false;
            for (int i = 0; i < idx; i++) {
                int v = volumeOfName(data.workouts.get(i), nl);
                if (v > 0) {
                    baseHas = true;
                    if (v > baseVol) baseVol = v;
                }
            }
            if (baseHas && vol > baseVol) return e.name + " — " + vol + " " + repeatWord(vol);
        }
        return null;
    }

    private static boolean hasWeight(ExerciseEntry e) {
        for (SetEntry s : e.sets) {
            if (Records.avgWeight(s.weight) > 0) return true;
        }
        return false;
    }

    /* суммарный объём повторений упражнения по всем его блокам тренировки (v2 §5.3) */
    private static int volumeOfName(Workout w, String nameLower) {
        int vol = 0;
        for (ExerciseEntry e : w.exercises) {
            if (!e.name.toLowerCase().equals(nameLower)) continue;
            for (SetEntry s : e.sets) vol += Math.max(s.sets, 0) * Records.repsAvg(s.reps);
        }
        return vol;
    }

    /* повторы карточки рекорда: текст подхода как введён («5», «8-10», «5+1»);
       нечисловой текст («макс») → 10 (repsAvg, v2 §5.3) */
    private static String repsText(SetEntry s) {
        String r = s.reps == null ? "" : s.reps.trim();
        return r.matches(".*\\d.*") ? r : String.valueOf(Records.repsAvg(s.reps));
    }

    /* средний вес карточки рекорда: целое — без дроби («125»), дробное — с запятой
       («82,5»), хвостовые нули срезаются (v2 §6.8) */
    public static String weightAvgText(double v) {
        if (v == Math.rint(v)) return String.valueOf((long) v);
        String s = String.format(Locale.US, "%.2f", v);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return s.replace('.', ',');
    }

    /* ---------- форматирование (v2: склонения §7, длительность §10.1, дата §5.1) ---------- */

    public static String exWord(int n) {
        int m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return "упражнение";
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) return "упражнения";
        return "упражнений";
    }

    public static String repeatWord(int n) {
        int m10 = n % 10, m100 = n % 100;
        if (m10 == 1 && m100 != 11) return "повторение";
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) return "повторения";
        return "повторений";
    }

    /* компактная длительность («1 ч 10 мин», §10.1); null или 0 → «—» (§6.7) */
    public static String durationCompact(Long mins) {
        if (mins == null || mins <= 0) return "—";
        long h = mins / 60;
        long m = mins % 60;
        if (h == 0) return m + " мин";
        if (m == 0) return h + " ч";
        return h + " ч " + m + " мин";
    }

    /* «21 ноября 2026, суббота» — вручную, без Locale-зависимостей (POC);
       нераспарсимая дата → строка как есть (§5.1) */
    public static String russianDate(String iso) {
        if (iso != null) {
            try {
                return russianDate(LocalDate.parse(iso.trim()));
            } catch (Exception e) {
                /* фолбэк ниже */
            }
        }
        return iso == null ? "" : iso;
    }

    private static String russianDate(LocalDate d) {
        String[] months = {
            "января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря"
        };
        String[] weekdays = {
            "понедельник", "вторник", "среда", "четверг",
            "пятница", "суббота", "воскресенье"
        };
        /* ISO: 1 = понедельник ... 7 = воскресенье */
        String weekday = weekdays[d.getDayOfWeek().getValue() - 1];
        return d.getDayOfMonth() + " " + months[d.getMonthValue() - 1]
            + " " + d.getYear() + ", " + weekday;
    }

    /* усечение имени по фактической ширине (v2 §6.3): имя + «…» влезает в avail */
    private static String truncateName(FontMetrics fm, String name, int avail) {
        if (fm.stringWidth(name) <= avail) return name;
        String dots = "…";
        int dotsW = fm.stringWidth(dots);
        int end = name.length();
        while (end > 1 && fm.stringWidth(name.substring(0, end)) + dotsW > avail) end--;
        return name.substring(0, end) + dots;
    }

    /* перенос значения «РЕКОРД!» на ≤2 строки по ширине плашки ([UX-B19]):
       влезает — одна строка; иначе жадный перенос по словам, остаток — строка 2
       с усечением «…»; «слово» шире строки предварительно режется по символам */
    private static String[] wrapRecTitle(FontMetrics fm, String text, int avail) {
        if (fm.stringWidth(text) <= avail) return new String[]{text};
        String[] ws = text.split(" ");
        if (fm.stringWidth(ws[0]) > avail) {
            int end = ws[0].length();
            while (end > 1 && fm.stringWidth(ws[0].substring(0, end)) > avail) end--;
            String[] split = new String[ws.length + 1];
            split[0] = ws[0].substring(0, end);
            split[1] = ws[0].substring(end);
            System.arraycopy(ws, 1, split, 2, ws.length - 1);
            ws = split;
        }
        StringBuilder l1 = new StringBuilder(ws[0]);
        int i = 1;
        while (i < ws.length && fm.stringWidth(l1 + " " + ws[i]) <= avail) {
            l1.append(' ').append(ws[i]);
            i++;
        }
        StringBuilder rest = new StringBuilder();
        for (int k = i; k < ws.length; k++) {
            if (k > i) rest.append(' ');
            rest.append(ws[k]);
        }
        if (rest.length() == 0) return new String[]{l1.toString()};
        return new String[]{l1.toString(), truncateName(fm, rest.toString(), avail)};
    }

    /* ---------- тела §6: Path2D из ресурса путей ---------- */
    /* SVG geometry: muscle-graph (MIT, lilbuda) ← react-muscle-highlighter
       (MIT, soroojshehryar). Источник: https://github.com/lilbuda/muscle-graph —
       адаптация координат react-muscle-highlighter без изменений. Атрибуция
       обязательна (MIT), см. шапку ресурса и docs/spec-fit-s2-muscle-map.md §6.7. */

    private static final class BodyView {
        final float[] vb = new float[4]; /* minX minY w h */
        final Path2D.Float sil = new Path2D.Float();
        final List<Zone> zones = new ArrayList<>();
    }

    private static final class Zone {
        final String group; /* null — «рельеф» (шея, предплечья, кисти, стопы…) */
        final Path2D.Float path;

        Zone(String group, Path2D.Float path) {
            this.group = group;
            this.path = path;
        }
    }

    private static volatile Map<String, BodyView> bodies; /* ленивый singleton (§6) */

    private static BodyView body(String sex, String view) throws IOException {
        Map<String, BodyView> cache = bodies;
        if (cache == null) {
            synchronized (CardRender.class) {
                if (bodies == null) bodies = loadBodies();
                cache = bodies;
            }
        }
        BodyView b = cache.get(sex + "/" + view);
        if (b == null) throw new IOException("bodymap: вид не найден " + sex + "/" + view);
        return b;
    }

    /* ресурс gym/web/bodymap-paths.txt: строки v|sex|view|vb, s|sex|view|d,
       z|sex|view|group|d («-» = без группы); порядок зон = порядок ассета */
    private static Map<String, BodyView> loadBodies() throws IOException {
        InputStream in = CardRender.class.getResourceAsStream("/gym/web/bodymap-paths.txt");
        if (in == null) {
            /* fallback точечной компиляции (javac -d out, AGENTS.md) — как у шрифтов */
            Path p = Path.of("src", "gym", "web", "bodymap-paths.txt");
            if (!Files.isRegularFile(p)) throw new IOException("Bundled resource not found: gym/web/bodymap-paths.txt");
            in = Files.newInputStream(p);
        }
        Map<String, BodyView> out = new java.util.LinkedHashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] f = line.split("\\|", -1);
                if (f.length < 4) throw new IOException("bodymap: битая строка ресурса");
                String key = f[1] + "/" + f[2];
                BodyView b = out.get(key);
                switch (f[0]) {
                    case "v": {
                        String[] vbf = f[3].trim().split("\\s+");
                        if (vbf.length != 4) throw new IOException("bodymap: битый viewBox");
                        BodyView nv = new BodyView();
                        for (int i = 0; i < 4; i++) nv.vb[i] = Float.parseFloat(vbf[i]);
                        out.put(key, nv);
                        break;
                    }
                    case "s":
                        if (b == null) throw new IOException("bodymap: силуэт до viewBox " + key);
                        b.sil.append(path2d(f[3]), false);
                        break;
                    case "z": {
                        if (b == null) throw new IOException("bodymap: зона до viewBox " + key);
                        b.zones.add(new Zone("-".equals(f[3]) ? null : f[3], path2d(f[4])));
                        break;
                    }
                    default:
                        throw new IOException("bodymap: неизвестная строка «" + f[0] + "»");
                }
            }
        }
        if (out.size() != 4) throw new IOException("bodymap: ожидалось 4 вида, а не " + out.size());
        return out;
    }

    /* парсер абсолютных M/L/C/Q/Z с неявным повторением команды (M повторяется
       как L); ресурс генерится нормализованным — дуги уже в кубических (§6) */
    private static Path2D.Float path2d(String d) {
        Path2D.Float p = new Path2D.Float(Path2D.WIND_NON_ZERO);
        int n = d.length();
        int[] pos = {0};
        char cmd = 0;
        float cx = 0, cy = 0, sx = 0, sy = 0;
        while (true) {
            while (pos[0] < n && d.charAt(pos[0]) == ' ') pos[0]++;
            if (pos[0] >= n) break;
            char ch = d.charAt(pos[0]);
            if (ch >= 'A' && ch <= 'Z') {
                cmd = ch;
                pos[0]++;
                continue;
            }
            if (cmd == 0) throw new IllegalArgumentException("bodymap: аргумент без команды");
            switch (cmd) {
                case 'M':
                    cx = sx = num(d, pos);
                    cy = sy = num(d, pos);
                    p.moveTo(cx, cy);
                    cmd = 'L'; /* неявное повторение M — линии (SVG) */
                    break;
                case 'L':
                    cx = num(d, pos);
                    cy = num(d, pos);
                    p.lineTo(cx, cy);
                    break;
                case 'C':
                    float x1 = num(d, pos), y1 = num(d, pos);
                    float x2 = num(d, pos), y2 = num(d, pos);
                    cx = num(d, pos);
                    cy = num(d, pos);
                    p.curveTo(x1, y1, x2, y2, cx, cy);
                    break;
                case 'Q':
                    float qx1 = num(d, pos), qy1 = num(d, pos);
                    cx = num(d, pos);
                    cy = num(d, pos);
                    p.quadTo(qx1, qy1, cx, cy);
                    break;
                case 'Z':
                    p.closePath();
                    cx = sx;
                    cy = sy;
                    break;
                default:
                    throw new IllegalArgumentException("bodymap: команда «" + cmd + "»");
            }
        }
        return p;
    }

    /* число начиная с pos[0] (пробелы-разделители, знак, точка, экспонента) */
    private static float num(String d, int[] pos) {
        int s = pos[0];
        while (s < d.length() && d.charAt(s) == ' ') s++;
        int e = s;
        if (e < d.length() && (d.charAt(e) == '-' || d.charAt(e) == '+')) e++;
        boolean digits = false;
        while (e < d.length() && d.charAt(e) >= '0' && d.charAt(e) <= '9') {
            e++;
            digits = true;
        }
        if (e < d.length() && d.charAt(e) == '.') {
            e++;
            while (e < d.length() && d.charAt(e) >= '0' && d.charAt(e) <= '9') {
                e++;
                digits = true;
            }
        }
        if (!digits) throw new IllegalArgumentException("bodymap: число не найдено на " + s);
        if (e < d.length() && (d.charAt(e) == 'e' || d.charAt(e) == 'E')) {
            int save = e;
            e++;
            if (e < d.length() && (d.charAt(e) == '-' || d.charAt(e) == '+')) e++;
            if (e < d.length() && d.charAt(e) >= '0' && d.charAt(e) <= '9') {
                while (e < d.length() && d.charAt(e) >= '0' && d.charAt(e) <= '9') e++;
            } else {
                e = save;
            }
        }
        pos[0] = e;
        return Float.parseFloat(d.substring(s, e));
    }

    /* пара тел (§4.3): front в 270, back в 270 + W_front + 20 — позиции от
       фактических ширин фигур (женский back шире в пропорции); пол из профиля:
       «ж» → женский набор, пусто/мусор → мужской (§5.4, паритет FIT-S2 §6.6) */
    private static void drawBodies(Graphics2D g, GymData data, Map<String, Integer> levels) throws IOException {
        String sex = data.profile != null && "ж".equals(data.profile.sex) ? "f" : "m";
        BodyView front = body(sex, "front");
        BodyView back = body(sex, "back");
        float scaleF = (float) (BODY_H / front.vb[3]);
        float xBack = BODY_X + front.vb[2] * scaleF + BODY_GAP;
        drawBody(g, front, BODY_X, levels);
        drawBody(g, back, xBack, levels);
    }

    /* порядок отрисовки §4.2: силуэт → зоны в порядке ассета (как bodySvg);
       зона без группы или группы без уровня — idle-«рельеф» */
    private static void drawBody(Graphics2D g, BodyView b, float x, Map<String, Integer> levels) {
        AffineTransform old = g.getTransform();
        double scale = (double) BODY_H / b.vb[3];
        g.translate(x, BODY_Y);
        g.scale(scale, scale);
        /* координаты путей — в единицах viewBox: минус сдвиг бокса (back-вид
           начинается с x=724, женский front с y=−40 — §4.3) */
        g.translate(-b.vb[0], -b.vb[1]);
        zone(g, b.sil, SIL_FILL, SIL_BD, 2.4, b.vb[3]);
        for (Zone z : b.zones) {
            Integer lvl = z.group == null ? null : levels.get(z.group);
            if (lvl == null) zone(g, z.path, IDLE_FILL, IDLE_BD, 1.7, b.vb[3]);
            else if (lvl >= 3) zone(g, z.path, LVL3_FILL, LVL3_BD, 2.5, b.vb[3]);
            else if (lvl == 2) zone(g, z.path, LVL2_FILL, LVL2_BD, 2.2, b.vb[3]);
            else zone(g, z.path, LVL1_FILL, LVL1_BD, 2.0, b.vb[3]);
        }
        g.setTransform(old);
    }

    /* заливка + обводка зоны; толщина задаётся в px при фигуре 720px и
       пересчитывается в единицы viewBox: px × vbH / 720 (§4.2) */
    private static void zone(Graphics2D g, Path2D.Float p, Color fill, Color bd, double px, double vbH) {
        g.setPaint(fill);
        g.fill(p);
        g.setColor(bd);
        g.setStroke(new BasicStroke((float) (px * vbH / BODY_H)));
        g.draw(p);
    }

    /* ---------- графические примитивы и шрифты ---------- */

    /* скруглённая полупрозрачная карточка (стекло) с опциональной рамкой;
       радиус параметром — плашки/строки v3 12px (§4) */
    private static void roundCard(Graphics2D g, int x, int y, int w, int h, Color fill, Color border, int radius) {
        var rr = new RoundRectangle2D.Float(x, y, w, h, radius, radius);
        g.setColor(fill);
        g.fill(rr);
        if (border != null) {
            g.setColor(border);
            g.setStroke(new BasicStroke(2f));
            g.draw(rr);
        }
    }

    /* пилюля-капсула статистики (§4 №3) — стекло без рамки, радиус = h/2 */
    private static void capsule(Graphics2D g, int x, int y, int w, int h) {
        var rr = new RoundRectangle2D.Float(x, y, w, h, h, h);
        g.setColor(CARD_FILL);
        g.fill(rr);
    }

    /* чипы легенды (§5.6): жадная укладка ≤ 1020px, максимум 2 строки, строки
       по центру холста; возвращает число строк (низ 1032/1066 — §4 №5) */
    private static int drawChips(Graphics2D g, FontMetrics fm, List<Chip> chips) {
        int n = chips.size();
        float[] w = new float[n];
        for (int i = 0; i < n; i++) {
            Chip c = chips.get(i);
            w[i] = 16 + 10 + fm.stringWidth(c.title) + 9 + fm.stringWidth(c.num);
        }
        List<List<Integer>> lines = new ArrayList<>(2);
        List<Integer> cur = new ArrayList<>();
        float curW = 0;
        for (int i = 0; i < n; i++) {
            float add = w[i] + (cur.isEmpty() ? 0 : 28);
            if (!cur.isEmpty() && curW + add > CHIPS_MAX_W) {
                lines.add(cur);
                cur = new ArrayList<>();
                curW = 0;
                add = w[i];
            }
            cur.add(i);
            curW += add;
        }
        if (!cur.isEmpty()) lines.add(cur);
        int lineCount = Math.min(lines.size(), 2);
        g.setFont(g.getFont().deriveFont(26f));
        for (int li = 0; li < lineCount; li++) {
            List<Integer> line = lines.get(li);
            float total = 0;
            for (int k = 0; k < line.size(); k++) {
                total += w[line.get(k)] + (k > 0 ? 28 : 0);
            }
            float x = 30 + (CHIPS_MAX_W - total) / 2f;
            float baseline = CHIPS_TOP + 24 + li * CHIPS_LINE_H;
            for (int k = 0; k < line.size(); k++) {
                Chip c = chips.get(line.get(k));
                g.setColor(c.dot);
                g.fillOval(Math.round(x), Math.round(baseline - 16), 16, 16);
                float tx = x + 26;
                g.setColor(TEXT_MAIN);
                g.drawString(c.title, tx, baseline);
                g.setColor(TEXT_MUTED);
                g.drawString(c.num, tx + fm.stringWidth(c.title) + 9, baseline);
                x += w[line.get(k)] + 28;
            }
        }
        return lineCount;
    }

    /* текст с межбуквенным трекингом (метка «УПРАЖНЕНИЯ», §4 №7) */
    private static void drawTracked(Graphics2D g, String s, float x, float y, float tracking) {
        FontMetrics fm = g.getFontMetrics();
        float cx = x;
        for (int i = 0; i < s.length(); i++) {
            String ch = String.valueOf(s.charAt(i));
            g.drawString(ch, cx, y);
            cx += fm.stringWidth(ch) + tracking;
        }
    }

    /* загрузка шрифта строго из bundled TTF — никаких системных шрифтов */
    private static Font loadFont(String name) throws IOException, java.awt.FontFormatException {
        try (InputStream in = CardRender.class.getResourceAsStream("/gym/web/fonts/" + name)) {
            if (in != null) return Font.createFont(Font.TRUETYPE_FONT, in);
        }
        /* fallback точечной компиляции (javac -d out, AGENTS.md): шрифты рядом с исходниками */
        Path p = Path.of("src", "gym", "web", "fonts", name);
        if (Files.isRegularFile(p)) {
            try (InputStream in = Files.newInputStream(p)) {
                return Font.createFont(Font.TRUETYPE_FONT, in);
            }
        }
        throw new IOException("Bundled font not found: gym/web/fonts/" + name);
    }
}
