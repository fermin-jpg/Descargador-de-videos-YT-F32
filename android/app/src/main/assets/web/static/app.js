// Interfaz móvil de Universal F32: una pantalla (descargas), una barra inferior y un panel que sube.
const $ = id => document.getElementById(id);
const native = window.F32Android || { readClipboard: () => '', getPref: () => '', setPref() {}, tick() {} };

/** Crea un elemento. El texto va siempre por textContent: los títulos vienen de internet. */
function el(tag, props = {}, ...children) {
    const node = document.createElement(tag);
    for (const [k, v] of Object.entries(props)) {
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
        else node.setAttribute(k, v);
    }
    node.append(...children.filter(Boolean));
    return node;
}
function icon(name) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
    use.setAttribute('href', '#i-' + name);
    svg.append(use);
    return svg;
}
function thumb(src, audio) {
    const box = el('div', { class: 'thumb' + (audio ? ' audio' : '') }, icon(audio ? 'music' : 'video'));
    if (src) {
        const img = el('img', { src, alt: '', loading: 'lazy' });
        img.addEventListener('error', () => img.remove());
        box.append(img);
    }
    return box;
}

// ── Servidor interno ────────────────────────────────────────────────────────
async function api(route, body) {
    const res = await fetch('api/' + route, body === undefined ? {} : {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
    });
    const raw = await res.text();
    let data;
    try { data = JSON.parse(raw); }
    catch (_) { throw new Error('La app no ha respondido bien (' + res.status + '). Vuelve a intentarlo.'); }
    if (!res.ok) throw new Error(data.detail || 'Algo ha fallado. Vuelve a intentarlo.');
    if (data.success === false) throw new Error(data.error || 'No se pudo completar.');
    return data;
}
const attempt = promise => promise.catch(err => snack(err.message));

// ── Aviso breve ─────────────────────────────────────────────────────────────
let snackTimer;
function snack(message, label, action) {
    const btn = $('snack').querySelector('button');
    $('snack').querySelector('span').textContent = message;
    btn.hidden = !label;
    btn.textContent = label || '';
    btn.onclick = () => { $('snack').classList.remove('show'); action && action(); };
    $('snack').classList.add('show');
    clearTimeout(snackTimer);
    snackTimer = setTimeout(() => $('snack').classList.remove('show'), 5000);
}

// ── Panel inferior ──────────────────────────────────────────────────────────
let analysis = 0; // cambia al cerrar el panel: un análisis antiguo ya no puede abrirlo
const sheetOpen = () => document.body.classList.contains('open');

function openSheet(body, foot = []) {
    $('sheet-body').replaceChildren(...body.filter(Boolean));
    $('sheet-foot').replaceChildren(...foot.filter(Boolean));
    $('sheet-body').scrollTop = 0;
    $('sheet').style.transform = '';
    $('snack').classList.remove('show');
    $('url-input').blur();
    $('app').inert = true;
    document.body.classList.add('open');
    $('sheet').focus({ preventScroll: true });
}
function closeSheet() {
    analysis++;
    $('sheet').style.transform = '';
    $('app').inert = false;
    document.body.classList.remove('open');
}
$('scrim').addEventListener('click', closeSheet);

// Arrastrar el tirador hacia abajo cierra el panel.
let dragFrom = null;
$('grip').addEventListener('pointerdown', e => {
    dragFrom = e.clientY;
    $('grip').setPointerCapture(e.pointerId);
    $('sheet').classList.add('dragging');
});
$('grip').addEventListener('pointermove', e => {
    if (dragFrom !== null) $('sheet').style.transform = `translateY(${Math.max(0, e.clientY - dragFrom)}px)`;
});
function endDrag(e) {
    if (dragFrom === null) return;
    const moved = e.clientY - dragFrom;
    dragFrom = null;
    $('sheet').classList.remove('dragging');
    if (moved > 90) closeSheet(); else $('sheet').style.transform = '';
}
$('grip').addEventListener('pointerup', endDrag);
$('grip').addEventListener('pointercancel', endDrag);

const title = text => el('h2', { id: 'sheet-title', class: 'clamp', text });
const sub = text => text ? el('p', { class: 'sub', text }) : null;

// ── Barra inferior: «Pegar» si está vacía, «Buscar» si hay texto ────────────
const input = $('url-input');
function syncDock() {
    const filled = !!input.value.trim();
    $('clear-btn').hidden = !filled;
    $('dock-icon').setAttribute('href', filled ? '#i-go' : '#i-paste');
    $('dock-label').textContent = filled ? 'Buscar' : 'Pegar';
}
input.addEventListener('input', syncDock);
$('clear-btn').addEventListener('click', () => { input.value = ''; syncDock(); input.focus(); });

const findUrl = text => (String(text).match(/https?:\/\/\S+/) || [])[0];

$('dock').addEventListener('submit', e => {
    e.preventDefault();
    native.tick();
    const typed = input.value.trim();
    if (!typed) {
        const copied = findUrl(native.readClipboard());
        if (!copied) { snack('No hay ningún enlace copiado'); return; }
        analyze(copied);
        return;
    }
    // «youtu.be/xxxx» escrito a mano también vale.
    const url = findUrl(typed) || (/^[\w-]+(\.[\w-]+)+\/\S*$/.test(typed) ? 'https://' + typed : null);
    if (!url) { snack('Eso no es un enlace. Copia el del vídeo y pulsa Pegar'); return; }
    analyze(url);
});

// ── Analizar un enlace ──────────────────────────────────────────────────────
async function analyze(url) {
    const mine = ++analysis;
    input.value = url;
    syncDock();
    openSheet([
        el('div', { class: 'loading' }, el('div', { class: 'spin' }),
            el('div', {}, title('Buscando el vídeo'), sub('Puede tardar medio minuto'))),
    ], [el('button', { class: 'plain', text: 'Cancelar', onclick: closeSheet })]);

    try {
        const data = await api('info', { url });
        if (mine !== analysis) return;
        if (data.type === 'playlist' && !data.videos.length) throw new Error('Esa lista está vacía o sus vídeos ya no están disponibles.');
        input.value = '';
        syncDock();
        if (data.type === 'drm_blocked') showProtected(data);
        else if (data.type === 'playlist') showPlaylist(data);
        else showVideo(data);
    } catch (err) {
        if (mine !== analysis) return;
        openSheet([title('No se pudo abrir el enlace'), sub(err.message)], [
            el('button', { class: 'primary', text: 'Reintentar', onclick: () => analyze(url) }),
            el('button', { class: 'plain', text: 'Cerrar', onclick: closeSheet }),
        ]);
    }
}

function showProtected(data) {
    openSheet([
        title(`${data.platform} no permite descargar`),
        sub('Sus vídeos están cifrados (DRM) y esta app no puede guardarlos.'),
        sub('Para verlos sin conexión, usa el botón de descarga de su propia aplicación.'),
    ], [el('button', { class: 'primary', text: 'Entendido', onclick: closeSheet })]);
}

// ── Elegir formato (recuerda lo último que elegiste) ────────────────────────
function formatPicker(qualities, onChange) {
    const audio = qualities.find(q => q.is_audio);
    const videos = qualities.filter(q => !q.is_audio);
    const wanted = parseInt(native.getPref('height'), 10) || 1080;
    // La guardada o, si este vídeo no la tiene, la siguiente más baja.
    let video = videos.find(q => q.height <= wanted) || videos[videos.length - 1];
    let mode = native.getPref('mode') === 'audio' && audio ? 'audio' : (video ? 'video' : 'audio');

    const options = el('div', { class: 'options' });
    const tab = (id, iconName, text) => el('button', {
        onclick: () => { native.tick(); mode = id; native.setPref('mode', id); draw(); },
    }, icon(iconName), text);
    const tabs = { video: tab('video', 'video', 'Vídeo'), audio: tab('audio', 'music', 'Música') };

    const choice = () => mode === 'audio'
        ? { id: audio.id, what: 'MP3' }
        : { id: video.id, what: video.id === 'best_video' ? 'vídeo' : `vídeo en ${video.height}p` };

    function draw() {
        for (const id in tabs) tabs[id].setAttribute('aria-pressed', id === mode);
        if (mode === 'audio') {
            options.replaceChildren(el('p', { text: 'MP3 a 320 kbps, con la miniatura como carátula y la letra si se encuentra.' }));
        } else {
            const names = { 2160: '4K', 1440: '2K', 1080: 'Full HD', 720: 'HD' };
            options.replaceChildren(el('div', { class: 'chips' }, ...videos.map(q => {
                const best = q.id === 'best_video';
                return el('button', {
                    class: best ? 'wide' : '',
                    'aria-pressed': q === video,
                    onclick: () => { native.tick(); video = q; if (!best) native.setPref('height', String(q.height)); draw(); },
                }, best ? 'La mejor disponible' : q.height + 'p', names[q.height] && !best ? el('small', { text: names[q.height] }) : null);
            })));
        }
        onChange(choice());
    }

    const tabRow = el('div', { class: 'seg' }, videos.length ? tabs.video : null, audio ? tabs.audio : null);
    return { nodes: [tabRow, options], draw, choice };
}

function showVideo(data) {
    const go = el('button', { class: 'primary', onclick: async () => {
        native.tick();
        go.disabled = true;
        try {
            await api('download', { url: data.url, quality_id: picker.choice().id, title: data.title, thumbnail: data.thumbnail });
            started();
        } catch (err) { go.disabled = false; snack(err.message); }
    } });
    const picker = formatPicker(data.qualities, c => { go.textContent = 'Descargar ' + c.what; });

    let cover = null;
    if (data.thumbnail) {
        const img = el('img', { src: data.thumbnail, alt: '' });
        cover = el('div', { class: 'cover' }, img, data.duration.includes('?') ? null : el('span', { text: data.duration }));
        img.addEventListener('error', () => cover.remove());
    }
    openSheet([cover, title(data.title), sub(data.uploader), ...picker.nodes], [go]);
    picker.draw();
}

function showPlaylist(data) {
    const picked = new Set(data.videos.keys());
    const count = el('span');
    const toggleAll = el('button', { onclick: () => {
        native.tick();
        const all = picked.size === data.videos.length;
        picked.clear();
        if (!all) data.videos.forEach((_, i) => picked.add(i));
        draw();
    } });
    const rows = data.videos.map((v, i) => el('button', {
        class: 'pl', role: 'checkbox',
        onclick: () => { native.tick(); picked.has(i) ? picked.delete(i) : picked.add(i); draw(); },
    }, el('div', { class: 'tick' }, icon('check')), thumb(v.thumbnail, false),
        el('div', { class: 'row-text' },
            el('div', { class: 'row-title', text: v.title }),
            v.duration.includes('?') ? null : el('div', { class: 'row-meta', text: v.duration }))));

    const go = el('button', { class: 'primary', onclick: async () => {
        native.tick();
        go.disabled = true;
        const quality_id = picker.choice().id;
        const items = [...picked].sort((a, b) => a - b).map(i => {
            const v = data.videos[i];
            return { url: v.url, title: v.title, thumbnail: v.thumbnail, quality_id };
        });
        try { await api('download/batch', { items }); started(); }
        catch (err) { go.disabled = false; snack(err.message); }
    } });
    const picker = formatPicker(data.qualities, () => draw());

    function draw() {
        rows.forEach((r, i) => r.setAttribute('aria-checked', picked.has(i)));
        count.textContent = `${picked.size} de ${data.videos.length}`;
        toggleAll.textContent = picked.size === data.videos.length ? 'Quitar todos' : 'Marcar todos';
        go.disabled = !picked.size;
        go.textContent = !picked.size ? 'Marca algún vídeo'
            : `Descargar ${picked.size} ${picker.choice().id.startsWith('mp3') ? 'MP3' : picked.size === 1 ? 'vídeo' : 'vídeos'}`;
    }
    openSheet([title(data.playlist_title), sub(data.playlist_uploader), ...picker.nodes,
        el('div', { class: 'pl-head' }, count, toggleAll), el('div', { class: 'pl-list' }, ...rows)], [go]);
    picker.draw();
}

function started() {
    closeSheet();
    $('scroll').scrollTop = 0;
    refreshJobs();
}

// ── Descargas en curso ──────────────────────────────────────────────────────
const jobRows = new Map();
let seen = null;       // terminadas ya conocidas, para avisar solo de las nuevas
let jobsTimer = null;
let refreshing = false;
let again = false;

async function refreshJobs() {
    if (refreshing) { again = true; return; }
    refreshing = true;
    clearTimeout(jobsTimer);
    let delay = 0;
    try {
        const { jobs } = await api('jobs');
        const done = jobs.filter(j => j.status === 'completed');
        const fresh = seen ? done.filter(j => !seen.has(j.id)) : [];
        seen = new Set(done.map(j => j.id));
        // Primero la lista de archivos y luego quitar la fila en curso: así no parpadea.
        if (fresh.length) await refreshFiles();
        drawJobs(jobs.filter(j => j.status !== 'completed'));
        if (fresh.length) {
            const last = fresh[fresh.length - 1];
            snack(last.quality_id.startsWith('mp3') ? 'Canción guardada' : 'Vídeo guardado', 'Abrir',
                () => attempt(api('file/open', { id: last.file_id })));
        }
        if (jobs.some(j => j.status !== 'completed' && j.status !== 'failed')) delay = 700;
    } catch (_) { delay = 2000; }
    refreshing = false;
    if (again) { again = false; refreshJobs(); }
    else if (delay) jobsTimer = setTimeout(refreshJobs, delay);
}

function drawJobs(jobs) {
    const ids = new Set(jobs.map(j => j.id));
    for (const [id, row] of jobRows) if (!ids.has(id)) { row.node.remove(); jobRows.delete(id); }
    jobs.forEach((job, i) => {
        let row = jobRows.get(job.id);
        if (!row) jobRows.set(job.id, row = createJobRow(job));
        if ($('jobs').children[i] !== row.node) $('jobs').insertBefore(row.node, $('jobs').children[i] || null);
        row.node.className = 'row job ' + job.status;
        row.fill.style.transform = `scaleX(${job.percent / 100})`;
        row.meta.textContent = describe(job);
        row.retry.hidden = job.status !== 'failed';
        row.cancel.setAttribute('aria-label', job.status === 'failed' ? 'Quitar de la lista' : 'Cancelar descarga');
    });
    syncEmpty();
}

function describe(job) {
    if (job.status === 'failed') return job.error;
    if (job.status !== 'downloading') return job.eta;
    const parts = [Math.floor(job.percent) + ' %'];
    if (/\d/.test(job.speed)) parts.push(job.speed.replace('iB', 'B').replace('.', ',').replace(/([\d])([KMGB])/, '$1 $2'));
    if (/\d/.test(job.eta)) parts.push('quedan ' + job.eta);
    return parts.join(', ');
}

function createJobRow(job) {
    const fill = el('div', { class: 'job-fill' });
    const meta = el('div', { class: 'row-meta' });
    const retry = el('button', { class: 'icon-btn', 'aria-label': 'Reintentar', onclick: async () => {
        native.tick();
        retry.disabled = true;
        await attempt(api('download', { url: job.url, quality_id: job.quality_id, title: job.title, thumbnail: job.thumbnail })
            .then(() => api('jobs/cancel', { id: job.id })));
        retry.disabled = false;
        refreshJobs();
    } }, icon('retry'));
    const cancel = el('button', { class: 'icon-btn', onclick: async () => {
        native.tick();
        await attempt(api('jobs/cancel', { id: job.id }));
        refreshJobs();
    } }, icon('x'));
    const node = el('div', {}, fill, thumb(job.thumbnail, job.quality_id.startsWith('mp3')),
        el('div', { class: 'row-text' }, el('div', { class: 'row-title', text: job.title }), meta), retry, cancel);
    return { node, fill, meta, retry, cancel };
}

// ── Archivos guardados ──────────────────────────────────────────────────────
let files = null;
let filter = 'all';

async function refreshFiles() {
    try { files = (await api('library')).files; drawFiles(); } catch (err) { snack(err.message); }
}

const size = b => b >= 1e9 ? (b / 1e9).toFixed(1).replace('.', ',') + ' GB'
    : b >= 1e6 ? Math.round(b / 1e6) + ' MB' : Math.max(1, Math.round(b / 1e3)) + ' KB';

function drawFiles() {
    const shown = files.filter(f => filter === 'all' || f.audio === (filter === 'audio'));
    $('files').replaceChildren(...shown.map(f => el('div', { class: 'row file' },
        el('button', { class: 'file-main', onclick: () => attempt(api('file/open', { id: f.id })) },
            thumb('api/thumb/' + encodeURIComponent(f.id), f.audio),
            el('div', { class: 'row-text' },
                el('div', { class: 'row-title', text: f.title }),
                el('div', { class: 'row-meta', text: `${f.ext}, ${size(f.size)}` }))),
        el('button', { class: 'icon-btn', 'aria-label': 'Más opciones', onclick: () => { native.tick(); showFileMenu(f); } }, icon('more')))));
    $('empty-filter').hidden = !files.length || shown.length > 0;
    $('empty-filter').textContent = filter === 'audio' ? 'Aún no has descargado música.' : 'Aún no has descargado vídeos.';
    syncEmpty();
}

function syncEmpty() {
    $('filters').hidden = !files || !files.length;
    $('empty').hidden = !files || files.length > 0 || jobRows.size > 0;
}

$('filters').addEventListener('click', e => {
    const btn = e.target.closest('button');
    if (!btn) return;
    native.tick();
    filter = btn.dataset.filter;
    for (const b of $('filters').children) b.setAttribute('aria-pressed', b === btn);
    drawFiles();
    $('scroll').scrollTop = 0;
});

const action = (iconName, text, onclick, cls = '', small) => el('button', { class: cls, onclick }, icon(iconName),
    el('span', {}, text, small ? el('small', { text: small }) : null));

function showFileMenu(f) {
    openSheet([title(f.title), sub(`${f.ext}, ${size(f.size)}`), el('div', { class: 'actions' },
        action('play', 'Abrir', () => { closeSheet(); attempt(api('file/open', { id: f.id })); }),
        action('share', 'Compartir', () => { closeSheet(); attempt(api('file/share', { id: f.id })); }),
        action('trash', 'Eliminar', () => confirmDelete(f), 'danger'))]);
}

function confirmDelete(f) {
    openSheet([title('¿Eliminar este archivo?'), sub(f.title), sub('Se borrará del móvil y no se puede recuperar.')], [
        el('button', { class: 'primary', text: 'Eliminar', onclick: async () => {
            closeSheet();
            await attempt(api('file/delete', { id: f.id }).then(() => snack('Archivo eliminado')));
            refreshFiles();
        } }),
        el('button', { class: 'plain', text: 'Cancelar', onclick: closeSheet }),
    ]);
}

// ── Ajustes ─────────────────────────────────────────────────────────────────
$('settings-btn').addEventListener('click', async () => {
    native.tick();
    const version = el('small', { text: 'Comprobando versión' });
    const update = action('retry', 'Actualizar el motor de descarga', async () => {
        update.disabled = true;
        version.textContent = 'Actualizando';
        try {
            const r = await api('engine/update', {});
            version.textContent = `${r.result === 'updated' ? 'Actualizado' : 'Ya tienes la última versión'}: ${r.version}`;
        } catch (err) { version.textContent = err.message; }
        update.disabled = false;
    });
    update.querySelector('span').append(version);
    openSheet([title('Ajustes'), el('div', { class: 'actions' },
        action('folder', 'Abrir la carpeta de descargas', () => { closeSheet(); attempt(api('open-folder', {})); }, '', 'Descargas/Universal F32'),
        update),
        sub('El motor se actualiza solo una vez al día. Si una web deja de funcionar, actualízalo aquí.')]);
    try {
        const e = await api('engine');
        if (!update.disabled) version.textContent = e.error ? 'No ha podido iniciarse: ' + e.error : e.ready ? `Versión ${e.version}` : 'Iniciándose';
    } catch (_) { version.textContent = ''; }
});

// ── Conexión con Android ────────────────────────────────────────────────────
window.f32SetUrl = url => analyze(url);                                                // «Compartir» desde otra app
window.f32Back = () => { if (!sheetOpen()) return false; closeSheet(); return true; }; // botón Atrás

// Al volver a la app puede haber archivos nuevos o borrados desde otro sitio.
document.addEventListener('visibilitychange', () => { if (!document.hidden) { refreshFiles(); refreshJobs(); } });

syncDock();
refreshFiles();
refreshJobs();
