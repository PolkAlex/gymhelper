'use strict';
/* [UX-T61] Node-сверка фикстур постера v3 (замечание 4 ревью к [UX-T61]).
   Фикстуры (а)/(б) из GymContractTest.java прогоняются через НАСТОЯЩИЙ
   workoutMuscleMap из web/app.js (запуск в node, без npm-зависимостей):
   группы/уровни и агрегаты (а) — 23 подхода / 4 012 кг / 472 повт. — обязаны
   совпасть с числами GymContractTest. Защита от дрифта app.js против Java-порта
   MuscleCatalog (§5.1/§5.2 спеки UX-T60): правка workoutMuscleMap/avgNum/repsAvg/
   setsCount/exMuscleTags/findCatalog/catalog.js краснит проверку — порты
   синхронизируются в том же PR. Фикстуры читаются из исходника GymContractTest
   (единый источник, дрифта фикстур не бывает); ожидания продублированы здесь
   с якорями на literal-проверки Java. Запуск: node tests/poster-fixtures-node.js
   (или автоматически через node tests/check.js). */
const fs = require('fs');
const path = require('path');

/* функция из исходника по имени с точной парой скобок (в перечисленных ниже
   функциях нет строк/регэкспов с фигурными скобками — захват безопасен) */
function grabFn(src, name) {
    const start = src.indexOf('function ' + name + '(');
    if (start < 0) throw new Error('app.js: не найдена функция ' + name);
    const open = src.indexOf('{', start);
    let depth = 0;
    for (let i = open; i < src.length; i++) {
        if (src[i] === '{') depth++;
        else if (src[i] === '}') {
            depth--;
            if (depth === 0) return src.slice(start, i + 1);
        }
    }
    throw new Error('app.js: не найден конец функции ' + name);
}

/* фикстура GymContractTest: строки {"имя", "вес", "подходы", "повторы"} (fixA)
   или {"имя", "подходы", "повторы"} (fixB, безвесовая) */
function parseFixture(javaSrc, name, cells) {
    const start = javaSrc.indexOf('String[][] ' + name + ' = {');
    if (start < 0) throw new Error('GymContractTest: не найдена фикстура ' + name);
    const block = javaSrc.slice(start, javaSrc.indexOf('};', start));
    const rows = [];
    const re = /\{([^{}]*)\}/g;
    let m;
    while ((m = re.exec(block)) !== null) {
        const vals = [];
        const cre = /"((?:[^"\\]|\\.)*)"/g;
        let c;
        while ((c = cre.exec(m[1])) !== null) vals.push(c[1]);
        if (vals.length === cells) rows.push(vals);
    }
    if (!rows.length) throw new Error('GymContractTest: фикстура ' + name + ' пуста');
    return rows;
}

/* «свои» упражнения фикстуры (а): customBiceps/customCore в GymContractTest */
function parseCustom(javaSrc, varName) {
    const nm = javaSrc.match(new RegExp(varName + '[.]n = "([^"]+)"'));
    if (!nm) throw new Error('GymContractTest: не найдено ' + varName + '.n');
    const tags = [];
    const re = new RegExp(varName + '[.]tags[.]add[(]"([^"]+)"[)]', 'g');
    let m;
    while ((m = re.exec(javaSrc)) !== null) tags.push(m[1]);
    return { n: nm[1], tags: tags };
}

function sameMap(a, b) {
    const ka = Object.keys(a).sort().join(',');
    const kb = Object.keys(b).sort().join(',');
    if (ka !== kb) return false;
    return Object.keys(a).every(function (k) { return String(a[k]) === String(b[k]); });
}
function run(fails) {
    const root = path.join(__dirname, '..');
    const cat = fs.readFileSync(path.join(root, 'web', 'catalog.js'), 'utf8');
    const app = fs.readFileSync(path.join(root, 'web', 'app.js'), 'utf8');
    const javaSrc = fs.readFileSync(path.join(root, 'tests', 'GymContractTest.java'), 'utf8');

    for (const anchor of ['rowSets == 23', 'rowTon - 4012', 'rowReps == 472']) {
        if (javaSrc.indexOf(anchor) < 0) {
            fails.push('poster-fixtures: в GymContractTest нет якоря «' + anchor + '» — синхронизируй tests/poster-fixtures-node.js');
        }
    }

    const fns = ['avgNum', 'repsAvg', 'setsCount', 'exTags', 'findCustom', 'exMuscleTags',
        'exVolume', 'mapGroupName', 'workoutMuscleMap']
        .map(function (n) { return grabFn(app, n); }).join('\n');
    const customs = [parseCustom(javaSrc, 'customBiceps'), parseCustom(javaSrc, 'customCore')];
    const api = new Function(cat + '\n' + fns +
        '\nvar G = ' + JSON.stringify({ customEx: customs }) + ';\n' +
        'return { workoutMuscleMap: workoutMuscleMap, exVolume: exVolume, repsAvg: repsAvg };')();

    const wA = { exercises: parseFixture(javaSrc, 'fixA', 4).map(function (r) {
        return { name: r[0], sets: [{ w: r[1], s: parseInt(r[2], 10), r: r[3] }] };
    }) };
    const wB = { exercises: parseFixture(javaSrc, 'fixB', 3).map(function (r) {
        return { name: r[0], sets: [{ w: '', s: parseInt(r[1], 10), r: r[2] }] };
    }) };
    const EXP_A = {
        sets: { chest: 11, triceps: 6, core: 6, biceps: 3 },
        lvl: { chest: 3, triceps: 2, core: 2, biceps: 1 },
        legend: ['Грудь 11', 'Кор и пресс 6', 'Трицепс 6', 'Бицепс 3'],
        setsTotal: 23, tonnage: 4012, repsTotal: 472,
    };
    const EXP_B = {
        sets: { chest: 7, triceps: 7, core: 6, back: 4 },
        lvl: { chest: 3, triceps: 3, core: 3, back: 2 },
        untagged: 0, /* Берпи/Скакалка — кардио каталога, не «untagged-свои» */
    };
    function strip(m) {
        const o = {};
        for (const k in m) o[k.slice(2)] = m[k]; /* ключи app.js с префиксом m: */
        return o;
    }

    const mapA = api.workoutMuscleMap(wA);
    if (!sameMap(strip(mapA.sets), EXP_A.sets)) {
        fails.push('poster-fixtures: (а) подходы групп app.js ' + JSON.stringify(strip(mapA.sets)) +
            ' != контракт ' + JSON.stringify(EXP_A.sets));
    }
    if (!sameMap(mapA.lvl, EXP_A.lvl)) {
        fails.push('poster-fixtures: (а) уровни app.js ' + JSON.stringify(mapA.lvl) +
            ' != контракт ' + JSON.stringify(EXP_A.lvl));
    }
    const legendA = mapA.legend.map(function (r) { return r.n + ' ' + r.sets; });
    if (legendA.join('###') !== EXP_A.legend.join('###')) {
        fails.push('poster-fixtures: (а) легенда app.js [' + legendA.join(', ') +
            '] != контракт [' + EXP_A.legend.join(', ') + ']');
    }
    let setsTotal = 0, tonnage = 0, repsTotal = 0;
    for (const e of wA.exercises) {
        for (const s of e.sets) {
            const n = s.s || 0;
            setsTotal += n;
            tonnage += api.exVolume({ sets: [s] });
            repsTotal += n * api.repsAvg(s.r);
        }
    }
    if (setsTotal !== EXP_A.setsTotal) fails.push('poster-fixtures: (а) Σ подходов ' + setsTotal + ' != ' + EXP_A.setsTotal);
    if (Math.round(tonnage) !== EXP_A.tonnage) fails.push('poster-fixtures: (а) тоннаж ' + Math.round(tonnage) + ' != ' + EXP_A.tonnage);
    if (repsTotal !== EXP_A.repsTotal) fails.push('poster-fixtures: (а) повторы ' + repsTotal + ' != ' + EXP_A.repsTotal);

    const mapB = api.workoutMuscleMap(wB);
    if (!sameMap(strip(mapB.sets), EXP_B.sets)) {
        fails.push('poster-fixtures: (б) подходы групп app.js ' + JSON.stringify(strip(mapB.sets)) +
            ' != контракт ' + JSON.stringify(EXP_B.sets));
    }
    if (!sameMap(mapB.lvl, EXP_B.lvl)) {
        fails.push('poster-fixtures: (б) уровни app.js ' + JSON.stringify(mapB.lvl) +
            ' != контракт ' + JSON.stringify(EXP_B.lvl));
    }
    if (mapB.untagged.length !== EXP_B.untagged) {
        fails.push('poster-fixtures: (б) untagged ' + JSON.stringify(mapB.untagged) +
            ' — кардио каталога не должно попадать в untagged');
    }
}

module.exports = run;
if (require.main === module) {
    const fails = [];
    try {
        run(fails);
    } catch (e) {
        fails.push('poster-fixtures: ' + e.message);
    }
    if (fails.length) {
        console.error('ПРОВАЛ (' + fails.length + '):\n - ' + fails.join('\n - '));
        process.exit(1);
    }
    console.log('POSTER FIXTURES OK');
}