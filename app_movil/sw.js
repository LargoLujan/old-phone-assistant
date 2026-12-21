// App «Webcam PC» del Note 10+: guarda la página para que la app abra aunque el portátil no esté a la vista
// (entonces la propia página dice «Sin conexión con el portátil»). El estado y los botones van siempre a la red.
const CACHE = "note10-v2";
const BASE = self.registration.scope;  // .../t/<clave>/
const PIEZAS = ["", "manifest.webmanifest", "icono-192.png", "icono-512.png", "icono-180.png"];

self.addEventListener("install", e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(PIEZAS.map(p => BASE + p))).then(() => self.skipWaiting()));
});

self.addEventListener("activate", e => {
  e.waitUntil(caches.keys()
    .then(ks => Promise.all(ks.filter(k => k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()));
});

function conLimite(promesa, ms) {
  return Promise.race([promesa, new Promise((_, no) => setTimeout(() => no(new Error("tiempo")), ms))]);
}

self.addEventListener("fetch", e => {
  const r = e.request;
  if (r.method !== "GET" || !r.url.startsWith(BASE)) return;
  const resto = r.url.slice(BASE.length).split("?")[0];
  if (resto === "estado") return;  // siempre en directo
  if (r.mode === "navigate" || resto === "" || resto === "index.html") {
    // primero la red (para recibir la página nueva); si el portátil no contesta en 3 s, la guardada
    e.respondWith(conLimite(fetch(r), 3000)
      .then(resp => {
        if (resp.ok) { const copia = resp.clone(); caches.open(CACHE).then(c => c.put(BASE, copia)); }
        return resp;
      })
      .catch(() => caches.match(BASE)));
    return;
  }
  e.respondWith(caches.match(r).then(g => g || fetch(r)));
});
