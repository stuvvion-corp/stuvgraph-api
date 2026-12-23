/*
 * StuvGraph: visitas, Web Vitals y pruebas A/B. Sin cookies y sin identificar a nadie. Solo si hay una prueba en marcha se
 * guarda en el navegador qué variante tocó, para que el visitante vea siempre la misma.
 */
(function () {
    var script = document.currentScript;
    var key = script && script.getAttribute('data-site');
    if (!key || navigator.webdriver) return;
    var endpoint = script.src.replace(/sdk\.js.*$/, 'events');
    var queue = [], timer;

    function device() { return innerWidth < 768 ? 'mobile' : innerWidth < 1024 ? 'tablet' : 'desktop'; }
    function push(event) {
        event.device = device();
        queue.push(event);
        clearTimeout(timer);
        timer = setTimeout(flush, 2000);
    }
    function flush() {
        if (!queue.length) return;
        // text/plain evita la petición previa de CORS; keepalive deja terminar el envío al cerrar la página.
        fetch(endpoint, {
            method: 'POST', body: JSON.stringify({ site: key, events: queue.splice(0, 50) }), keepalive: true, credentials: 'omit',
            headers: { 'Content-Type': 'text/plain' },
        }).catch(function () { });
    }

    // Pruebas A/B. `experiment` es el `meta.experiment` que devuelve la lectura pública del contenido.
    var PREFIX = 'stuvgraph:ab:', memory = {};
    function load(id) { try { return JSON.parse(localStorage.getItem(PREFIX + id)) || memory[id]; } catch (e) { return memory[id]; } }
    function save(id, state) { memory[id] = state; try { localStorage.setItem(PREFIX + id, JSON.stringify(state)); } catch (e) { } }
    function known() {
        var ids = Object.keys(memory);
        try { for (var i = 0; i < localStorage.length; i++) { var k = localStorage.key(i); if (k.indexOf(PREFIX) === 0 && !memory[k.slice(PREFIX.length)]) ids.push(k.slice(PREFIX.length)); } } catch (e) { }
        return ids;
    }
    function draw(variants) {
        var total = variants.reduce(function (sum, v) { return sum + v.weight; }, 0), at = Math.random() * total;
        for (var i = 0; i < variants.length; i++) { at -= variants[i].weight; if (at < 0) return variants[i]; }
        return variants[0];
    }
    /** Cuenta que el visitante vio la variante. Una vez por visitante. */
    function exposure(experiment, key) {
        var state = load(experiment.id);
        if (state && state.variant === key && state.seen) return;
        save(experiment.id, { variant: key, goal: experiment.goal, seen: true });
        push({ type: 'exposure', experiment: experiment.id, variant: key, path: location.pathname });
    }
    /** Cuenta el objetivo en las pruebas que el visitante vio: por nombre de evento, o de una prueba concreta por su id. */
    function conversion(goal) {
        known().forEach(function (id) {
            var state = load(id);
            if (!state || !state.seen || state.done || (id !== goal && !(state.goal && state.goal.type === 'EVENT' && state.goal.value === goal))) return;
            convert(id, state);
        });
    }
    function convert(id, state) {
        state.done = true;
        save(id, state);
        push({ type: 'conversion', experiment: id, variant: state.variant, path: location.pathname });
    }
    function reached(path) {
        known().forEach(function (id) {
            var state = load(id);
            if (state && state.seen && !state.done && state.goal && state.goal.type === 'PATH' && state.goal.value.replace(/\/+$/, '') === path.replace(/\/+$/, '')) convert(id, state);
        });
    }
    /** Elige la variante del visitante (siempre la misma) y la cuenta como vista. */
    function variant(experiment) {
        var state = load(experiment.id);
        var chosen = experiment.variants.filter(function (v) { return state && v.key === state.variant; })[0] || draw(experiment.variants);
        exposure(experiment, chosen.key);
        return chosen;
    }
    // Lo que la página pidió antes de cargar este script: window.stuvgraph = { q: [['conversion', 'compra']] }.
    var waiting = (window.stuvgraph && window.stuvgraph.q) || [];
    window.stuvgraph = { variant: variant, exposure: exposure, conversion: conversion, q: { push: function (call) { window.stuvgraph[call[0]].apply(null, call.slice(1)); } } };

    // Visitas: una vista inicia visita si llega desde otro dominio (o sin procedencia) y no es una recarga ni «atrás».
    var last;
    function host(url) { try { return new URL(url).hostname; } catch (e) { return ''; } }
    function view(first) {
        if (location.pathname === last) return;
        last = location.pathname;
        reached(last);
        var from = host(document.referrer), nav = performance.getEntriesByType('navigation')[0];
        var entry = !!first && from !== location.hostname && (!nav || nav.type === 'navigate' || nav.type === 'prerender');
        push({ type: 'view', path: last, entry: entry, referrer: entry && from ? from : undefined });
    }
    waiting.forEach(function (call) { window.stuvgraph.q.push(call); });
    view(true);
    ['pushState', 'replaceState'].forEach(function (name) {
        var original = history[name];
        history[name] = function () { var result = original.apply(this, arguments); view(false); return result; };
    });
    addEventListener('popstate', function () { view(false); });

    // Web Vitals: se atribuyen a la página que se cargó, aunque después se navegue sin recargar.
    var loaded = location.pathname, sent = {};
    var lcp = 0, inp = 0, cls = 0, windowSum = 0, windowStart = 0, windowLast = 0, shifts = false;
    function vital(name, value) {
        if (sent[name]) return;
        sent[name] = true;
        push({ type: 'vital', name: name, value: Math.round(value * 1000) / 1000, path: loaded });
    }
    function observe(type, options, each) {
        try {
            if (PerformanceObserver.supportedEntryTypes.indexOf(type) < 0) return false;
            options.type = type; options.buffered = true;
            new PerformanceObserver(function (list) { list.getEntries().forEach(each); }).observe(options);
            return true;
        } catch (e) { return false; }
    }
    observe('navigation', {}, function (e) { if (e.responseStart > 0) vital('TTFB', e.responseStart); });
    observe('paint', {}, function (e) { if (e.name === 'first-contentful-paint') vital('FCP', e.startTime); });
    observe('largest-contentful-paint', {}, function (e) { lcp = e.startTime; });
    observe('event', { durationThreshold: 40 }, function (e) { if (e.interactionId && e.duration > inp) inp = e.duration; });
    // CLS: la mayor ventana de cambios separados por menos de 1 s y de 5 s como máximo.
    shifts = observe('layout-shift', {}, function (e) {
        if (e.hadRecentInput) return;
        if (windowSum && e.startTime - windowLast < 1000 && e.startTime - windowStart < 5000) windowSum += e.value;
        else { windowSum = e.value; windowStart = e.startTime; }
        windowLast = e.startTime;
        cls = Math.max(cls, windowSum);
    });
    function report() {
        if (lcp) { vital('LCP', lcp); if (shifts) vital('CLS', cls); }
        if (inp) vital('INP', inp);
        flush();
    }
    addEventListener('visibilitychange', function () { if (document.visibilityState === 'hidden') report(); });
    addEventListener('pagehide', report);
})();
