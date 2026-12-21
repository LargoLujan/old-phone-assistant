// enviar_audio.cpp — manda audio del portátil al Note por el túnel de adb (fase 3 de plan_nativo.md, 7-12-2026).
//
//   enviar_audio.exe <puerto> sistema <segundos> [grabacion.wav]
//       lo que suena en el portátil (WASAPI loopback del altavoz por defecto). Mientras dura, reproduce silencio
//       en ese mismo altavoz para que Windows no deje de entregar audio cuando no suena nada (si no, el tiempo
//       se encogería). Si se da grabacion.wav, guarda lo enviado (16 kHz mono) para repetir la prueba después.
//   enviar_audio.exe <puerto> proceso <pid> <segundos> [grabacion.wav]
//       solo lo que suena en un programa (y los procesos que cuelgan de él), con la captura por proceso de
//       Windows 11: así no se mezcla la música de otro programa. El tiempo lo lleva el reloj (QPC): si el
//       programa calla y Windows no entrega nada, se mete silencio, para que el tiempo no se encoja.
//   enviar_audio.exe <puerto> ficheros <pausa_ms> <a.wav> [b.wav ...] [--guardar salida.wav]
//       ficheros wav, uno tras otro con una pausa de silencio, a ritmo real (para comprobar la cadena).
//   enviar_audio.exe sesiones
//       qué programas tienen sonido abierto en el altavoz y cuánto suenan (sin conectar con el móvil).
//   enviar_audio.exe <puerto> conversacion [--resto sistema|proceso:<pid>|fichero:<wav>|ninguno]
//                    [--micro defecto|id:<id del dispositivo>|fichero:<wav>|<nombre>|ninguno]
//                    [--segundos N] [--grabar-yo yo.wav] [--grabar-todo todo.wav] [--evento-parar <nombre>]
//       (versión 2, desde el 7-12) dos canales: el resto (un programa, o TODAS las salidas activas mezcladas) y
//       «yo» (el micrófono). Graba en el portátil si se le pide, aunque se caiga el móvil. Puerto 0 = solo grabar.
//   enviar_audio.exe micros
//       los micrófonos del portátil («*» = el predeterminado).
//
// Conecta a 127.0.0.1:<puerto>, que adb lleva al móvil:  adb forward tcp:<puerto> localabstract:note10mando_audio
// Protocolo (little endian): cabecera "N10A" + uint32 versión (1) + uint32 frecuencia (16000) + uint32 canales (1);
// luego bloques de 20 ms: uint64 posición (muestras desde el principio) + uint32 n + n muestras int16.
// La posición deja ver huecos: si se descarta un bloque, el móvil mete silencio y lo cuenta.
// Por la salida de errores, una línea por segundo: nivel, huecos, cola y descartes.

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audiopolicy.h>
#include <endpointvolume.h>
#include <functiondiscoverykeys_devpkey.h>
#include <ksmedia.h>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "mmdevapi.lib")

// De audioclientactivationparams.h (Windows 11; el SDK 10.0.19041 instalado no lo trae).
enum TipoActivacion { ACTIVACION_NORMAL = 0, ACTIVACION_LOOPBACK_PROCESO = 1 };
enum ModoLoopbackProceso { INCLUIR_ARBOL_PROCESO = 0, EXCLUIR_ARBOL_PROCESO = 1 };
struct ParamsLoopbackProceso { DWORD TargetProcessId; ModoLoopbackProceso ProcessLoopbackMode; };
struct ParamsActivacion { TipoActivacion ActivationType; ParamsLoopbackProceso ProcessLoopbackParams; };
#define DISPOSITIVO_LOOPBACK_PROCESO L"VAD\\Process_Loopback"

// Recibe el resultado de ActivateAudioInterfaceAsync (tiene que ser ágil: puede llamarse desde otro hilo).
struct Activador : IActivateAudioInterfaceCompletionHandler, IAgileObject {
    LONG refs = 1; HANDLE listo = CreateEventW(nullptr, TRUE, FALSE, nullptr); HRESULT hr = E_FAIL; IAudioClient* cliente = nullptr;
    STDMETHODIMP QueryInterface(REFIID riid, void** p) override {
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IActivateAudioInterfaceCompletionHandler)) *p = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
        else if (riid == __uuidof(IAgileObject)) *p = static_cast<IAgileObject*>(this);
        else { *p = nullptr; return E_NOINTERFACE; }
        AddRef(); return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return InterlockedIncrement(&refs); }
    STDMETHODIMP_(ULONG) Release() override { ULONG r = InterlockedDecrement(&refs); if (!r) delete this; return r; }
    STDMETHODIMP ActivateCompleted(IActivateAudioInterfaceAsyncOperation* op) override {
        HRESULT hrAct = E_FAIL; IUnknown* unk = nullptr;
        HRESULT h = op->GetActivateResult(&hrAct, &unk);
        hr = FAILED(h) ? h : hrAct;
        if (SUCCEEDED(hr) && unk) hr = unk->QueryInterface(__uuidof(IAudioClient), (void**)&cliente);
        if (unk) unk->Release();
        SetEvent(listo); return S_OK;
    }
};

static uint64_t qpc100ns() {
    LARGE_INTEGER f, c; QueryPerformanceFrequency(&f); QueryPerformanceCounter(&c);
    return (uint64_t)((double)c.QuadPart * 1e7 / (double)f.QuadPart);
}

static std::string nombreProceso(DWORD pid) {
    std::string r = "?";
    HANDLE h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (h) {
        wchar_t w[MAX_PATH]; DWORD n = MAX_PATH;
        if (QueryFullProcessImageNameW(h, 0, w, &n)) {
            char a[MAX_PATH * 3]; WideCharToMultiByte(CP_UTF8, 0, w, -1, a, sizeof a, nullptr, nullptr);
            r = a; size_t k = r.find_last_of("\\/"); if (k != std::string::npos) r = r.substr(k + 1);
        }
        CloseHandle(h);
    }
    return r;
}

static const int SR = 16000;
static const int BLOQUE = 320;                 // 20 ms
static const size_t COLA_MAX = SR * 10;        // más de 10 s sin poder enviar: se descarta (y se cuenta)

// ------------------------------------------------------------------ remuestreo (sinc con ventana de Hann)
struct Remuestreo {
    double paso, fc; int medio;
    std::vector<float> buf; double pos = 0;
    explicit Remuestreo(int de) {
        paso = de / (double)SR;
        fc = (de > SR ? SR / (double)de : 1.0) * 0.9;          // corte al 90 % del Nyquist de salida
        medio = (int)std::ceil(16.0 / fc);                      // 16 cruces por cero a cada lado
        buf.assign(medio, 0.0f);                                // arranca con ceros a la izquierda
        pos = medio;
    }
    void meter(const float* x, size_t n, std::vector<float>& sal) {
        buf.insert(buf.end(), x, x + n);
        const double PI = 3.14159265358979323846;
        while (true) {
            int c = (int)std::floor(pos);
            if (c + medio >= (int)buf.size()) break;
            double acc = 0, peso = 0;
            for (int i = c - medio + 1; i <= c + medio; i++) {
                double t = i - pos;
                if (std::fabs(t) >= medio) continue;
                double a = PI * fc * t;
                double s = (a == 0) ? 1.0 : std::sin(a) / a;
                double w = 0.5 * (1 + std::cos(PI * t / medio));
                double k = s * w;
                acc += k * buf[i]; peso += k;
            }
            sal.push_back((float)(peso != 0 ? acc / peso : 0));
            pos += paso;
        }
        int tirar = (int)std::floor(pos) - medio;
        if (tirar > 0) { buf.erase(buf.begin(), buf.begin() + tirar); pos -= tirar; }
    }
};

// ------------------------------------------------------------------ wav de salida (cabecera al día cada segundo)
struct Wav {
    FILE* f = nullptr; uint32_t datos = 0;
    bool abrir(const char* ruta) {
        f = fopen(ruta, "wb"); if (!f) return false;
        uint8_t cab[44] = {0}; fwrite(cab, 1, 44, f); cabecera(); return true;
    }
    void cabecera() {
        if (!f) return;
        long fin = ftell(f);
        auto u32 = [&](uint32_t v) { fwrite(&v, 4, 1, f); };
        auto u16 = [&](uint16_t v) { fwrite(&v, 2, 1, f); };
        fseek(f, 0, SEEK_SET);
        fwrite("RIFF", 1, 4, f); u32(36 + datos); fwrite("WAVEfmt ", 1, 8, f); u32(16); u16(1); u16(1);
        u32(SR); u32(SR * 2); u16(2); u16(16); fwrite("data", 1, 4, f); u32(datos);
        fseek(f, fin < 44 ? 44 : fin, SEEK_SET);
    }
    void escribir(const int16_t* x, size_t n) { if (f) { fwrite(x, 2, n, f); datos += (uint32_t)(n * 2); } }
    void cerrar() { if (f) { cabecera(); fclose(f); f = nullptr; } }
};

// ------------------------------------------------------------------ cola entre la captura y el envío
struct Cola {
    std::mutex m; std::condition_variable cv;
    std::deque<int16_t> d; uint64_t posicion = 0;   // posición de la primera muestra de d
    uint64_t descartadas = 0; size_t maxima = 0; bool fin = false;
    void meter(const std::vector<float>& x, Wav* wav) {
        std::vector<int16_t> s(x.size());
        for (size_t i = 0; i < x.size(); i++) {
            float v = x[i] * 32767.0f; if (v > 32767) v = 32767; if (v < -32768) v = -32768;
            s[i] = (int16_t)std::lrint(v);
        }
        if (wav) wav->escribir(s.data(), s.size());
        std::lock_guard<std::mutex> g(m);
        d.insert(d.end(), s.begin(), s.end());
        while (d.size() > COLA_MAX) { d.erase(d.begin(), d.begin() + BLOQUE); posicion += BLOQUE; descartadas += BLOQUE; }
        if (d.size() > maxima) maxima = d.size();
        cv.notify_one();
    }
    void terminar() { std::lock_guard<std::mutex> g(m); fin = true; cv.notify_one(); }
};

static std::atomic<bool> g_seguir{true};
static std::atomic<bool> g_fallo_envio{false};

static BOOL WINAPI alCtrlC(DWORD) { g_seguir = false; return TRUE; }

static void hiloEnvio(SOCKET s, Cola* c) {
    std::vector<uint8_t> paquete(12 + BLOQUE * 2);
    while (true) {
        uint64_t pos; std::vector<int16_t> b;
        {
            std::unique_lock<std::mutex> g(c->m);
            c->cv.wait(g, [&] { return c->d.size() >= BLOQUE || c->fin; });
            if (c->d.empty() && c->fin) break;
            size_t n = c->d.size() >= BLOQUE ? BLOQUE : c->d.size();
            pos = c->posicion;
            b.assign(c->d.begin(), c->d.begin() + n);
            c->d.erase(c->d.begin(), c->d.begin() + n);
            c->posicion += n;
        }
        uint32_t n = (uint32_t)b.size();
        memcpy(paquete.data(), &pos, 8); memcpy(paquete.data() + 8, &n, 4);
        memcpy(paquete.data() + 12, b.data(), n * 2);
        int total = 12 + (int)n * 2, hecho = 0;
        while (hecho < total) {
            int r = send(s, (const char*)paquete.data() + hecho, total - hecho, 0);
            if (r <= 0) { fprintf(stderr, "FALLO al enviar (%d): el móvil cerró la conexión\n", WSAGetLastError()); g_fallo_envio = true; g_seguir = false; return; }
            hecho += r;
        }
    }
}

// ------------------------------------------------------------------ nivel por segundo
struct Nivel {
    double suma2 = 0, pico = 0; size_t n = 0;
    void meter(const std::vector<float>& x) { for (float v : x) { suma2 += (double)v * v; double a = std::fabs(v); if (a > pico) pico = a; } n += x.size(); }
    std::string texto() {
        char t[64];
        double rms = n ? std::sqrt(suma2 / n) : 0;
        snprintf(t, sizeof t, "nivel %6.1f dBFS pico %6.1f", rms > 0 ? 20 * std::log10(rms) : -120.0, pico > 0 ? 20 * std::log10(pico) : -120.0);
        suma2 = 0; pico = 0; n = 0; return t;
    }
};

// ------------------------------------------------------------------ leer un wav (PCM 16/24/32 o float 32, cualquier frecuencia)
static bool leerWav(const char* ruta, std::vector<float>& mono, int& frecuencia) {
    FILE* f = fopen(ruta, "rb"); if (!f) return false;
    std::vector<uint8_t> todo; uint8_t b[65536]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0) todo.insert(todo.end(), b, b + n);
    fclose(f);
    if (todo.size() < 12 || memcmp(todo.data(), "RIFF", 4) || memcmp(todo.data() + 8, "WAVE", 4)) return false;
    uint16_t formato = 0, canales = 0, bits = 0; uint32_t sr = 0; size_t p = 12; const uint8_t* datos = nullptr; uint32_t largo = 0;
    while (p + 8 <= todo.size()) {
        uint32_t tam; memcpy(&tam, todo.data() + p + 4, 4);
        if (!memcmp(todo.data() + p, "fmt ", 4)) {
            memcpy(&formato, todo.data() + p + 8, 2); memcpy(&canales, todo.data() + p + 10, 2);
            memcpy(&sr, todo.data() + p + 12, 4); memcpy(&bits, todo.data() + p + 22, 2);
            if (formato == 0xFFFE && tam >= 40) memcpy(&formato, todo.data() + p + 32, 2);   // subformato de WAVE_FORMAT_EXTENSIBLE
        } else if (!memcmp(todo.data() + p, "data", 4)) {
            datos = todo.data() + p + 8; largo = (uint32_t)std::min<size_t>(tam, todo.size() - p - 8);
        }
        p += 8 + tam + (tam & 1);
    }
    if (!datos || !canales || !sr) return false;
    int bpm = bits / 8; size_t cuadros = largo / (bpm * canales);
    mono.resize(cuadros); frecuencia = (int)sr;
    for (size_t i = 0; i < cuadros; i++) {
        double acc = 0;
        for (int c = 0; c < canales; c++) {
            const uint8_t* q = datos + (i * canales + c) * bpm; double v = 0;
            if (formato == 3 && bits == 32) { float x; memcpy(&x, q, 4); v = x; }
            else if (formato == 1 && bits == 16) { int16_t x; memcpy(&x, q, 2); v = x / 32768.0; }
            else if (formato == 1 && bits == 24) { int32_t x = (q[0] << 8) | (q[1] << 16) | (q[2] << 24); v = x / 2147483648.0; }
            else if (formato == 1 && bits == 32) { int32_t x; memcpy(&x, q, 4); v = x / 2147483648.0; }
            else return false;
            acc += v;
        }
        mono[i] = (float)(acc / canales);
    }
    return true;
}

// ------------------------------------------------------------------ modos
static int modoFicheros(Cola& cola, Wav* wav, int pausaMs, const std::vector<std::string>& rutas) {
    std::vector<float> todo;
    for (auto& r : rutas) {
        std::vector<float> m; int sr;
        if (!leerWav(r.c_str(), m, sr)) { fprintf(stderr, "FALLO: no sé leer %s\n", r.c_str()); return 2; }
        Remuestreo rs(sr); std::vector<float> s;
        rs.meter(m.data(), m.size(), s);
        std::vector<float> cola16(rs.medio * 2, 0.0f); rs.meter(cola16.data(), cola16.size(), s);   // vacía el filtro
        fprintf(stderr, "%s: %.2f s a %d Hz -> %zu muestras a 16 kHz\n", r.c_str(), m.size() / (double)sr, sr, s.size());
        todo.insert(todo.end(), s.begin(), s.end());
        todo.insert(todo.end(), (size_t)SR * pausaMs / 1000, 0.0f);
    }
    auto t0 = std::chrono::steady_clock::now(); Nivel nivel; size_t enviado = 0; int seg = 0;
    while (enviado < todo.size() && g_seguir) {
        size_t n = std::min<size_t>(BLOQUE, todo.size() - enviado);
        std::vector<float> b(todo.begin() + enviado, todo.begin() + enviado + n);
        cola.meter(b, wav); nivel.meter(b); enviado += n;
        if (enviado / SR > (size_t)seg) {
            seg = (int)(enviado / SR);
            size_t enCola; uint64_t desc; { std::lock_guard<std::mutex> g(cola.m); enCola = cola.d.size(); desc = cola.descartadas; }
            fprintf(stderr, "t=%3ds %s | cola %.2f s | descartes %llu\n", seg, nivel.texto().c_str(), enCola / (double)SR, (unsigned long long)desc);
            if (wav) wav->cabecera();
        }
        std::this_thread::sleep_until(t0 + std::chrono::microseconds((long long)(enviado * 1000000.0 / SR)));
    }
    return 0;
}

#define COMPROBAR(hr, que) if (FAILED(hr)) { fprintf(stderr, "FALLO en %s: 0x%08lX\n", que, (unsigned long)(hr)); return 3; }

static int modoSistema(Cola& cola, Wav* wav, double segundos) {
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED); COMPROBAR(hr, "CoInitializeEx");
    IMMDeviceEnumerator* en = nullptr; IMMDevice* dev = nullptr;
    hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en); COMPROBAR(hr, "MMDeviceEnumerator");
    hr = en->GetDefaultAudioEndpoint(eRender, eConsole, &dev); COMPROBAR(hr, "altavoz por defecto");
    IPropertyStore* props = nullptr;
    if (SUCCEEDED(dev->OpenPropertyStore(STGM_READ, &props))) {
        PROPVARIANT v; PropVariantInit(&v);
        if (SUCCEEDED(props->GetValue(PKEY_Device_FriendlyName, &v)) && v.vt == VT_LPWSTR) {
            char nombre[256]; WideCharToMultiByte(CP_UTF8, 0, v.pwszVal, -1, nombre, sizeof nombre, nullptr, nullptr);
            fprintf(stderr, "Altavoz: %s\n", nombre);
        }
        PropVariantClear(&v); props->Release();
    }
    IAudioClient* cap = nullptr; IAudioClient* ren = nullptr;
    hr = dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&cap); COMPROBAR(hr, "Activate captura");
    WAVEFORMATEX* wf = nullptr; hr = cap->GetMixFormat(&wf); COMPROBAR(hr, "GetMixFormat");
    bool flotante = wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
        (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE && ((WAVEFORMATEXTENSIBLE*)wf)->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT);
    int canales = wf->nChannels, bits = wf->wBitsPerSample, sr = (int)wf->nSamplesPerSec;
    fprintf(stderr, "Formato del altavoz: %d Hz, %d canales, %d bits%s\n", sr, canales, bits, flotante ? " (float)" : "");
    if (!flotante && bits != 16 && bits != 32) { fprintf(stderr, "FALLO: formato no previsto\n"); return 3; }
    hr = cap->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 2000000, 0, wf, nullptr); COMPROBAR(hr, "Initialize loopback");
    IAudioCaptureClient* cc = nullptr; hr = cap->GetService(__uuidof(IAudioCaptureClient), (void**)&cc); COMPROBAR(hr, "IAudioCaptureClient");
    // silencio en el mismo altavoz: así el motor de audio no se para y el loopback entrega paquetes siempre
    hr = dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&ren); COMPROBAR(hr, "Activate silencio");
    hr = ren->Initialize(AUDCLNT_SHAREMODE_SHARED, 0, 2000000, 0, wf, nullptr); COMPROBAR(hr, "Initialize silencio");
    IAudioRenderClient* rc = nullptr; hr = ren->GetService(__uuidof(IAudioRenderClient), (void**)&rc); COMPROBAR(hr, "IAudioRenderClient");
    UINT32 tamRen = 0; ren->GetBufferSize(&tamRen);
    BYTE* p = nullptr;
    if (SUCCEEDED(rc->GetBuffer(tamRen, &p))) rc->ReleaseBuffer(tamRen, AUDCLNT_BUFFERFLAGS_SILENT);
    hr = ren->Start(); COMPROBAR(hr, "Start silencio");
    hr = cap->Start(); COMPROBAR(hr, "Start loopback");

    Remuestreo rs(sr); Nivel nivel; std::vector<float> mono, sal;
    uint64_t esperado = UINT64_MAX, huecos = 0, huecoCuadros = 0, discont = 0, silenciosos = 0, cuadrosFuente = 0;
    auto t0 = std::chrono::steady_clock::now(); int seg = 0;
    while (g_seguir) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        UINT32 relleno = 0;
        if (SUCCEEDED(ren->GetCurrentPadding(&relleno)) && tamRen > relleno && SUCCEEDED(rc->GetBuffer(tamRen - relleno, &p)))
            rc->ReleaseBuffer(tamRen - relleno, AUDCLNT_BUFFERFLAGS_SILENT);
        UINT32 paquete = 0;
        while (SUCCEEDED(cc->GetNextPacketSize(&paquete)) && paquete > 0) {
            BYTE* d = nullptr; UINT32 n = 0; DWORD flags = 0; UINT64 posDev = 0, posQpc = 0;
            hr = cc->GetBuffer(&d, &n, &flags, &posDev, &posQpc); if (FAILED(hr)) break;
            sal.clear();
            if (esperado != UINT64_MAX && posDev > esperado) {        // el altavoz avanzó sin darnos esos cuadros: silencio
                uint64_t falta = posDev - esperado; huecos++; huecoCuadros += falta;
                std::vector<float> z((size_t)std::min<uint64_t>(falta, (uint64_t)sr * 10), 0.0f);
                rs.meter(z.data(), z.size(), sal);
            }
            esperado = posDev + n;
            if (flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY) discont++;
            mono.assign(n, 0.0f);
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) silenciosos++;
            else {
                for (UINT32 i = 0; i < n; i++) {
                    double acc = 0;
                    for (int c = 0; c < canales; c++) {
                        size_t k = (size_t)i * canales + c;
                        if (flotante) acc += ((float*)d)[k];
                        else if (bits == 16) acc += ((int16_t*)d)[k] / 32768.0;
                        else acc += ((int32_t*)d)[k] / 2147483648.0;
                    }
                    mono[i] = (float)(acc / canales);
                }
            }
            cc->ReleaseBuffer(n);
            cuadrosFuente += n;
            rs.meter(mono.data(), mono.size(), sal);
            if (!sal.empty()) { cola.meter(sal, wav); nivel.meter(sal); }
        }
        double t = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if ((int)t > seg) {
            seg = (int)t;
            size_t enCola; uint64_t desc; { std::lock_guard<std::mutex> g(cola.m); enCola = cola.d.size(); desc = cola.descartadas; }
            fprintf(stderr, "t=%3ds %s | audio %.2f s | huecos %llu (%.3f s) | discont %llu | cola %.2f s | descartes %llu\n",
                seg, nivel.texto().c_str(), cuadrosFuente / (double)sr, (unsigned long long)huecos, huecoCuadros / (double)sr,
                (unsigned long long)discont, enCola / (double)SR, (unsigned long long)desc);
            if (wav) wav->cabecera();
        }
        if (t >= segundos) break;
    }
    cap->Stop(); ren->Stop();
    fprintf(stderr, "Fin de la captura: %.2f s de audio en %.2f s de reloj, %llu paquetes en silencio, %llu huecos\n",
        cuadrosFuente / (double)sr, std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(),
        (unsigned long long)silenciosos, (unsigned long long)huecos);
    cc->Release(); rc->Release(); cap->Release(); ren->Release(); CoTaskMemFree(wf); dev->Release(); en->Release();
    CoUninitialize();
    return 0;
}

static int modoProceso(Cola& cola, Wav* wav, DWORD pid, double segundos) {
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED); COMPROBAR(hr, "CoInitializeEx");
    fprintf(stderr, "Programa: %s (pid %lu) y los que cuelgan de él\n", nombreProceso(pid).c_str(), (unsigned long)pid);
    ParamsActivacion pa = {}; pa.ActivationType = ACTIVACION_LOOPBACK_PROCESO;
    pa.ProcessLoopbackParams.TargetProcessId = pid; pa.ProcessLoopbackParams.ProcessLoopbackMode = INCLUIR_ARBOL_PROCESO;
    PROPVARIANT pv; PropVariantInit(&pv); pv.vt = VT_BLOB; pv.blob.cbSize = sizeof pa; pv.blob.pBlobData = (BYTE*)&pa;
    Activador* act = new Activador(); IActivateAudioInterfaceAsyncOperation* op = nullptr;
    hr = ActivateAudioInterfaceAsync(DISPOSITIVO_LOOPBACK_PROCESO, __uuidof(IAudioClient), &pv, act, &op); COMPROBAR(hr, "ActivateAudioInterfaceAsync");
    if (WaitForSingleObject(act->listo, 10000) != WAIT_OBJECT_0) { fprintf(stderr, "FALLO: Windows no activó la captura del programa\n"); return 3; }
    COMPROBAR(act->hr, "activar la captura del programa");
    IAudioClient* cap = act->cliente; cap->AddRef();
    op->Release(); act->Release();
    // la captura por proceso no tiene formato propio: se pide 48 kHz estéreo de 16 bits (como el ejemplo de Microsoft)
    const int sr = 48000, canales = 2;
    WAVEFORMATEX wf = {}; wf.wFormatTag = WAVE_FORMAT_PCM; wf.nChannels = canales; wf.nSamplesPerSec = sr; wf.wBitsPerSample = 16;
    wf.nBlockAlign = (WORD)(canales * 2); wf.nAvgBytesPerSec = sr * wf.nBlockAlign;
    HANDLE evento = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    hr = cap->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM,
                         2000000, 0, &wf, nullptr); COMPROBAR(hr, "Initialize captura del programa");
    hr = cap->SetEventHandle(evento); COMPROBAR(hr, "SetEventHandle");
    IAudioCaptureClient* cc = nullptr; hr = cap->GetService(__uuidof(IAudioCaptureClient), (void**)&cc); COMPROBAR(hr, "IAudioCaptureClient");
    hr = cap->Start(); COMPROBAR(hr, "Start captura del programa");
    const uint64_t qpc0 = qpc100ns();
    auto marco = [&](uint64_t q) -> int64_t { return (int64_t)((q > qpc0 ? q - qpc0 : 0) * (double)sr / 1e7); };

    Remuestreo rs(sr); Nivel nivel; std::vector<float> mono, sal;
    int64_t producidos = 0; uint64_t huecos = 0, huecoCuadros = 0, recortes = 0, rellenoReloj = 0, discont = 0, silenciosos = 0, paquetes = 0;
    uint64_t ultimoPaquete = qpc0;
    auto silencio = [&](int64_t n) { if (n <= 0) return; std::vector<float> z((size_t)n, 0.0f); rs.meter(z.data(), z.size(), sal); producidos += n; };
    auto t0 = std::chrono::steady_clock::now(); int seg = 0;
    while (g_seguir) {
        WaitForSingleObject(evento, 20);
        sal.clear();
        UINT32 paquete = 0;
        while (SUCCEEDED(cc->GetNextPacketSize(&paquete)) && paquete > 0) {
            BYTE* d = nullptr; UINT32 n = 0; DWORD flags = 0; UINT64 posDev = 0, posQpc = 0;
            hr = cc->GetBuffer(&d, &n, &flags, &posDev, &posQpc); if (FAILED(hr)) break;
            paquetes++; ultimoPaquete = qpc100ns();
            int64_t donde = marco(posQpc), saltar = 0;
            if (donde - producidos > sr / 50) { huecos++; huecoCuadros += donde - producidos; silencio(donde - producidos); }   // faltó audio
            else if (producidos - donde > sr / 50) { saltar = std::min<int64_t>(producidos - donde, n); recortes++; }      // ya se rellenó ese trozo
            if (flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY) discont++;
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) silenciosos++;
            mono.assign(n - (UINT32)saltar, 0.0f);
            if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT))
                for (UINT32 i = (UINT32)saltar; i < n; i++) {
                    const int16_t* m = (const int16_t*)d + (size_t)i * canales;
                    mono[i - saltar] = (float)((m[0] + m[1]) / 65536.0);
                }
            cc->ReleaseBuffer(n);
            rs.meter(mono.data(), mono.size(), sal); producidos += (int64_t)mono.size();
        }
        // el programa calla y Windows no entrega nada: silencio hasta 100 ms antes de ahora (margen para paquetes tardíos)
        uint64_t ahora = qpc100ns();
        if (ahora - ultimoPaquete > 2000000) {
            int64_t hasta = marco(ahora) - sr / 10;
            if (hasta > producidos) { rellenoReloj += hasta - producidos; silencio(hasta - producidos); }
        }
        if (!sal.empty()) { cola.meter(sal, wav); nivel.meter(sal); }
        double t = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if ((int)t > seg) {
            seg = (int)t;
            size_t enCola; uint64_t desc; { std::lock_guard<std::mutex> g(cola.m); enCola = cola.d.size(); desc = cola.descartadas; }
            fprintf(stderr, "t=%3ds %s | audio %.2f s | paquetes %llu | huecos %llu (%.3f s) | recortes %llu | relleno por reloj %.2f s | cola %.2f s | descartes %llu\n",
                seg, nivel.texto().c_str(), producidos / (double)sr, (unsigned long long)paquetes, (unsigned long long)huecos, huecoCuadros / (double)sr,
                (unsigned long long)recortes, rellenoReloj / (double)sr, enCola / (double)SR, (unsigned long long)desc);
            if (wav) wav->cabecera();
        }
        if (t >= segundos) break;
    }
    cap->Stop();
    fprintf(stderr, "Fin de la captura: %.2f s de audio en %.2f s de reloj; %llu paquetes (%llu en silencio), %llu huecos, %llu recortes, %.2f s rellenos por reloj, %llu discontinuidades\n",
        producidos / (double)sr, std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(),
        (unsigned long long)paquetes, (unsigned long long)silenciosos, (unsigned long long)huecos, (unsigned long long)recortes,
        rellenoReloj / (double)sr, (unsigned long long)discont);
    cc->Release(); cap->Release(); CloseHandle(evento);
    CoUninitialize();
    return 0;
}

// Todas las salidas activas (altavoces, cascos, USB...), no solo la predeterminada: un programa puede sonar por
// otra (el 7-12 Edge no salía por la predeterminada). Una línea por sesión; al final, la salida.
static int modoSesiones() {
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED); COMPROBAR(hr, "CoInitializeEx");
    IMMDeviceEnumerator* en = nullptr; IMMDeviceCollection* salidas = nullptr;
    hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en); COMPROBAR(hr, "MMDeviceEnumerator");
    hr = en->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &salidas); COMPROBAR(hr, "EnumAudioEndpoints");
    UINT nd = 0; salidas->GetCount(&nd);
    struct S { DWORD pid; AudioSessionState estado; IAudioMeterInformation* m; float pico; std::string salida; };
    std::vector<S> v;
    for (UINT d = 0; d < nd; d++) {
        IMMDevice* dev = nullptr; if (FAILED(salidas->Item(d, &dev))) continue;
        std::string nombreSalida = "?";
        IPropertyStore* props = nullptr;
        if (SUCCEEDED(dev->OpenPropertyStore(STGM_READ, &props))) {
            PROPVARIANT pv; PropVariantInit(&pv);
            if (SUCCEEDED(props->GetValue(PKEY_Device_FriendlyName, &pv)) && pv.vt == VT_LPWSTR) {
                char b[256]; WideCharToMultiByte(CP_UTF8, 0, pv.pwszVal, -1, b, sizeof b, nullptr, nullptr); nombreSalida = b;
            }
            PropVariantClear(&pv); props->Release();
        }
        IAudioSessionManager2* mgr = nullptr; IAudioSessionEnumerator* lista = nullptr;
        if (SUCCEEDED(dev->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr, (void**)&mgr)) && SUCCEEDED(mgr->GetSessionEnumerator(&lista))) {
            int n = 0; lista->GetCount(&n);
            for (int i = 0; i < n; i++) {
                IAudioSessionControl* c = nullptr; if (FAILED(lista->GetSession(i, &c))) continue;
                IAudioSessionControl2* c2 = nullptr; IAudioMeterInformation* m = nullptr; S s = {0, AudioSessionStateInactive, nullptr, 0, nombreSalida};
                if (SUCCEEDED(c->QueryInterface(__uuidof(IAudioSessionControl2), (void**)&c2))) { c2->GetProcessId(&s.pid); c2->Release(); }
                c->GetState(&s.estado);
                if (SUCCEEDED(c->QueryInterface(__uuidof(IAudioMeterInformation), (void**)&m))) s.m = m;
                c->Release(); v.push_back(s);
            }
        }
        if (lista) lista->Release(); if (mgr) mgr->Release(); dev->Release();
    }
    for (int k = 0; k < 20; k++) {      // pico durante 1 s
        for (auto& s : v) { float p = 0; if (s.m && SUCCEEDED(s.m->GetPeakValue(&p)) && p > s.pico) s.pico = p; }
        Sleep(50);
    }
    for (auto& s : v) {
        const char* e = s.estado == AudioSessionStateActive ? "activa" : s.estado == AudioSessionStateInactive ? "inactiva" : "caducada";
        printf("pid %6lu  %-28s %-9s pico %6.1f dBFS  en %s\n", (unsigned long)s.pid, s.pid ? nombreProceso(s.pid).c_str() : "(sistema)", e,
            s.pico > 0 ? 20 * std::log10(s.pico) : -120.0, s.salida.c_str());
        if (s.m) s.m->Release();
    }
    salidas->Release(); en->Release(); CoUninitialize();
    return 0;
}

// ================================================================== modo conversación (versión 2, 7-12-2026)
// Dos canales a 16 kHz sobre una línea de tiempo común (el reloj QPC): canal 0 = «el resto» (un programa, o todas
// las salidas activas mezcladas) y canal 1 = «yo» (el micrófono del portátil). El móvil decide quién habla por la
// energía de cada canal. Además graba en el portátil si se le pide: --grabar-yo (solo el micro) y --grabar-todo
// (la mezcla). La grabación no depende del móvil: si se cae el enlace, sigue hasta --evento-parar, el límite de
// tiempo (--segundos) o Ctrl+C.

static std::string utf8(const wchar_t* w) {
    char b[512]; WideCharToMultiByte(CP_UTF8, 0, w, -1, b, sizeof b, nullptr, nullptr); return b;
}

static std::string nombreDispositivo(IMMDevice* dev) {
    std::string r = "?"; IPropertyStore* props = nullptr;
    if (SUCCEEDED(dev->OpenPropertyStore(STGM_READ, &props))) {
        PROPVARIANT v; PropVariantInit(&v);
        if (SUCCEEDED(props->GetValue(PKEY_Device_FriendlyName, &v)) && v.vt == VT_LPWSTR) r = utf8(v.pwszVal);
        PropVariantClear(&v); props->Release();
    }
    return r;
}

// Un canal de la línea de tiempo. Varias fuentes pueden sumar en el mismo (todas las salidas, en «el resto»).
struct Pista {
    std::mutex m; std::deque<float> d; int64_t inicio = 0;     // posición (a 16 kHz) de d[0]
    void escribir(int64_t pos, const float* x, size_t n) {
        std::lock_guard<std::mutex> g(m);
        if (pos < inicio) { size_t s = (size_t)std::min<int64_t>(inicio - pos, (int64_t)n); x += s; n -= s; pos += s; }   // llegó tarde: eso ya salió
        if (!n) return;
        size_t off = (size_t)(pos - inicio);
        if (off + n > (size_t)SR * 60) return;                                                // más de 1 min adelantada: algo va mal, se ignora
        if (d.size() < off + n) d.resize(off + n, 0.0f);
        for (size_t i = 0; i < n; i++) d[off + i] += x[i];
    }
    void sacar(int64_t hasta, std::vector<float>& out) {       // [inicio, hasta): lo que no llegó, silencio
        std::lock_guard<std::mutex> g(m);
        size_t n = (size_t)(hasta - inicio); out.assign(n, 0.0f);
        size_t k = std::min<size_t>(n, d.size());
        std::copy(d.begin(), d.begin() + k, out.begin()); d.erase(d.begin(), d.begin() + k);
        inicio = hasta;
    }
};

// Una fuente: un IAudioClient ya iniciado (micro, salida en loopback o un programa). Su hilo coloca cada paquete en
// su sitio por la hora QPC del paquete; si no llega nada (nadie suena), mete silencio por reloj.
struct Fuente {
    std::string nombre; Pista* pista = nullptr; IAudioClient* cli = nullptr; IAudioCaptureClient* cc = nullptr;
    HANDLE evento = nullptr; int sr = 48000, canales = 2, bits = 16; bool flotante = false;
    std::thread hilo; std::atomic<bool> muerta{false};
};

static void hiloFuente(Fuente* f, uint64_t qpc0) {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    const int sr = f->sr;
    auto marco = [&](uint64_t q) -> int64_t { return (int64_t)((q > qpc0 ? q - qpc0 : 0) * (double)sr / 1e7); };
    Remuestreo rs(sr); std::vector<float> mono, sal;
    int64_t producidos = 0, escrito16 = 0; uint64_t ultimoPaquete = qpc0;
    auto silencio = [&](int64_t n) { if (n <= 0) return; std::vector<float> z((size_t)n, 0.0f); rs.meter(z.data(), z.size(), sal); producidos += n; };
    while (g_seguir) {
        if (f->evento) WaitForSingleObject(f->evento, 20); else std::this_thread::sleep_for(std::chrono::milliseconds(10));
        sal.clear();
        UINT32 paquete = 0; HRESULT hr = S_OK;
        while (SUCCEEDED(hr = f->cc->GetNextPacketSize(&paquete)) && paquete > 0) {
            BYTE* d = nullptr; UINT32 n = 0; DWORD flags = 0; UINT64 posDev = 0, posQpc = 0;
            hr = f->cc->GetBuffer(&d, &n, &flags, &posDev, &posQpc); if (FAILED(hr)) break;
            ultimoPaquete = qpc100ns();
            int64_t donde = marco(posQpc), saltar = 0;
            if (donde - producidos > sr / 50) silencio(donde - producidos);                                   // faltó audio
            else if (producidos - donde > sr / 50) saltar = std::min<int64_t>(producidos - donde, n);         // ya se rellenó
            mono.assign(n - (UINT32)saltar, 0.0f);
            if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT))
                for (UINT32 i = (UINT32)saltar; i < n; i++) {
                    double acc = 0;
                    for (int c = 0; c < f->canales; c++) {
                        size_t k = (size_t)i * f->canales + c;
                        if (f->flotante) acc += ((float*)d)[k];
                        else if (f->bits == 16) acc += ((int16_t*)d)[k] / 32768.0;
                        else acc += ((int32_t*)d)[k] / 2147483648.0;
                    }
                    mono[i - saltar] = (float)(acc / f->canales);
                }
            f->cc->ReleaseBuffer(n);
            rs.meter(mono.data(), mono.size(), sal); producidos += (int64_t)mono.size();
        }
        if (FAILED(hr)) {   // p. ej. se desenchufaron los cascos: el canal sigue, en silencio
            fprintf(stderr, "AVISO: %s dejó de dar audio (0x%08lX); su canal sigue en silencio\n", f->nombre.c_str(), (unsigned long)hr);
            f->muerta = true; break;
        }
        uint64_t ahora = qpc100ns();
        if (ahora - ultimoPaquete > 2000000) { int64_t hasta = marco(ahora) - sr / 10; if (hasta > producidos) silencio(hasta - producidos); }
        if (!sal.empty()) { f->pista->escribir(escrito16, sal.data(), sal.size()); escrito16 += (int64_t)sal.size(); }
    }
    f->cli->Stop();
    CoUninitialize();
}

// Un wav como fuente, a ritmo real (para probar la lógica de turnos con dos canales sin que hable nadie).
struct FuenteFichero { std::string nombre; Pista* pista = nullptr; std::vector<float> m; std::thread hilo; };

static FuenteFichero* abrirFichero(const std::string& ruta, Pista* pista) {
    std::vector<float> mono; int sr = 0;
    if (!leerWav(ruta.c_str(), mono, sr)) { fprintf(stderr, "FALLO: no sé leer %s\n", ruta.c_str()); return nullptr; }
    FuenteFichero* f = new FuenteFichero(); f->pista = pista; f->nombre = "fichero " + ruta;
    if (sr == SR) f->m = std::move(mono);
    else { Remuestreo rs(sr); mono.resize(mono.size() + (size_t)sr, 0.0f); rs.meter(mono.data(), mono.size(), f->m); }
    return f;
}

static void hiloFichero(FuenteFichero* f, uint64_t qpc0) {
    int64_t escrito = 0; const int64_t n = (int64_t)f->m.size();
    while (g_seguir && escrito < n) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        int64_t hasta = std::min<int64_t>(n, (int64_t)((qpc100ns() - qpc0) * (double)SR / 1e7));
        if (hasta > escrito) { f->pista->escribir(escrito, f->m.data() + escrito, (size_t)(hasta - escrito)); escrito = hasta; }
    }
}

// Abre un dispositivo: el micro (captura normal) o una salida (loopback). Formato: el del dispositivo.
static Fuente* abrirDispositivo(IMMDevice* dev, bool loopback, Pista* pista) {
    Fuente* f = new Fuente(); f->pista = pista; f->nombre = nombreDispositivo(dev);
    if (FAILED(dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&f->cli))) { delete f; return nullptr; }
    WAVEFORMATEX* wf = nullptr;
    if (FAILED(f->cli->GetMixFormat(&wf))) { f->cli->Release(); delete f; return nullptr; }
    f->flotante = wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
        (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE && ((WAVEFORMATEXTENSIBLE*)wf)->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT);
    f->canales = wf->nChannels; f->bits = wf->wBitsPerSample; f->sr = (int)wf->nSamplesPerSec;
    HRESULT hr = (!f->flotante && f->bits != 16 && f->bits != 32) ? E_FAIL
        : f->cli->Initialize(AUDCLNT_SHAREMODE_SHARED, loopback ? AUDCLNT_STREAMFLAGS_LOOPBACK : 0, 10000000, 0, wf, nullptr);
    CoTaskMemFree(wf);
    if (SUCCEEDED(hr)) hr = f->cli->GetService(__uuidof(IAudioCaptureClient), (void**)&f->cc);
    if (SUCCEEDED(hr)) hr = f->cli->Start();
    if (FAILED(hr)) { fprintf(stderr, "AVISO: no puedo abrir %s (0x%08lX)\n", f->nombre.c_str(), (unsigned long)hr); f->cli->Release(); delete f; return nullptr; }
    return f;
}

// Abre la captura de un programa (y los que cuelgan de él), como en el modo «proceso».
static Fuente* abrirProceso(DWORD pid, Pista* pista) {
    ParamsActivacion pa = {}; pa.ActivationType = ACTIVACION_LOOPBACK_PROCESO;
    pa.ProcessLoopbackParams.TargetProcessId = pid; pa.ProcessLoopbackParams.ProcessLoopbackMode = INCLUIR_ARBOL_PROCESO;
    PROPVARIANT pv; PropVariantInit(&pv); pv.vt = VT_BLOB; pv.blob.cbSize = sizeof pa; pv.blob.pBlobData = (BYTE*)&pa;
    Activador* act = new Activador(); IActivateAudioInterfaceAsyncOperation* op = nullptr;
    HRESULT hr = ActivateAudioInterfaceAsync(DISPOSITIVO_LOOPBACK_PROCESO, __uuidof(IAudioClient), &pv, act, &op);
    if (FAILED(hr) || WaitForSingleObject(act->listo, 10000) != WAIT_OBJECT_0 || FAILED(act->hr)) {
        fprintf(stderr, "FALLO: Windows no activó la captura del programa %lu\n", (unsigned long)pid);
        if (op) op->Release(); act->Release(); return nullptr;
    }
    Fuente* f = new Fuente(); f->pista = pista; f->nombre = nombreProceso(pid) + " (pid " + std::to_string(pid) + ")";
    f->cli = act->cliente; f->cli->AddRef(); op->Release(); act->Release();
    f->sr = 48000; f->canales = 2; f->bits = 16; f->flotante = false;
    WAVEFORMATEX wf = {}; wf.wFormatTag = WAVE_FORMAT_PCM; wf.nChannels = 2; wf.nSamplesPerSec = 48000; wf.wBitsPerSample = 16;
    wf.nBlockAlign = 4; wf.nAvgBytesPerSec = 48000 * 4;
    f->evento = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    hr = f->cli->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM,
                            2000000, 0, &wf, nullptr);
    if (SUCCEEDED(hr)) hr = f->cli->SetEventHandle(f->evento);
    if (SUCCEEDED(hr)) hr = f->cli->GetService(__uuidof(IAudioCaptureClient), (void**)&f->cc);
    if (SUCCEEDED(hr)) hr = f->cli->Start();
    if (FAILED(hr)) { fprintf(stderr, "FALLO al iniciar la captura del programa (0x%08lX)\n", (unsigned long)hr); f->cli->Release(); delete f; return nullptr; }
    return f;
}

// Paquetes ya hechos para el móvil (cada uno, 20 ms de los dos canales). Si el móvil se cae, se deja de enviar
// pero no de grabar.
struct ColaPaquetes {
    std::mutex m; std::condition_variable cv; std::deque<std::vector<uint8_t>> d; bool fin = false; uint64_t descartados = 0;
    void meter(std::vector<uint8_t>&& p) {
        std::lock_guard<std::mutex> g(m);
        d.push_back(std::move(p)); while (d.size() > 500) { d.pop_front(); descartados++; }     // 10 s
        cv.notify_one();
    }
    void terminar() { std::lock_guard<std::mutex> g(m); fin = true; cv.notify_one(); }
};
static std::atomic<bool> g_envio_caido{false};

static void hiloEnvioPaquetes(SOCKET s, ColaPaquetes* c) {
    while (true) {
        std::vector<uint8_t> p;
        { std::unique_lock<std::mutex> g(c->m); c->cv.wait(g, [&] { return !c->d.empty() || c->fin; });
          if (c->d.empty()) break; p = std::move(c->d.front()); c->d.pop_front(); }
        int hecho = 0;
        while (hecho < (int)p.size()) {
            int r = send(s, (const char*)p.data() + hecho, (int)p.size() - hecho, 0);
            if (r <= 0) { fprintf(stderr, "El móvil cerró la conexión (%d)\n", WSAGetLastError()); g_envio_caido = true; return; }
            hecho += r;
        }
    }
}

static int modoConversacion(int argc, char** argv) {
    int puerto = atoi(argv[1]);
    std::string resto = "sistema", micro = "defecto", rutaYo, rutaTodo, nombreEvento; double segundos = 14400;
    for (int i = 3; i + 1 < argc; i += 2) {
        std::string k = argv[i], v = argv[i + 1];
        if (k == "--resto") resto = v; else if (k == "--micro") micro = v; else if (k == "--segundos") segundos = atof(v.c_str());
        else if (k == "--grabar-yo") rutaYo = v; else if (k == "--grabar-todo") rutaTodo = v; else if (k == "--evento-parar") nombreEvento = v;
        else { fprintf(stderr, "opción desconocida: %s\n", k.c_str()); return 1; }
    }
    HANDLE evParar = nullptr;
    if (!nombreEvento.empty()) {
        int nw = MultiByteToWideChar(CP_UTF8, 0, nombreEvento.c_str(), -1, nullptr, 0); std::wstring w(nw, 0);
        MultiByteToWideChar(CP_UTF8, 0, nombreEvento.c_str(), -1, &w[0], nw);
        evParar = OpenEventW(SYNCHRONIZE, FALSE, w.c_str());
        if (!evParar) { fprintf(stderr, "FALLO: no encuentro el evento de parar %s\n", nombreEvento.c_str()); return 1; }
    }
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED); COMPROBAR(hr, "CoInitializeEx");
    IMMDeviceEnumerator* en = nullptr;
    hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en); COMPROBAR(hr, "MMDeviceEnumerator");
    Pista pistas[2]; std::vector<Fuente*> fuentes; std::vector<FuenteFichero*> ficheros;
    // canal 0: el resto
    if (resto.rfind("fichero:", 0) == 0) {
        if (FuenteFichero* f = abrirFichero(resto.substr(8), &pistas[0])) ficheros.push_back(f); else return 3;
    } else if (resto == "sistema") {
        IMMDeviceCollection* salidas = nullptr; UINT nd = 0;
        if (SUCCEEDED(en->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &salidas))) salidas->GetCount(&nd);
        for (UINT i = 0; i < nd; i++) { IMMDevice* d = nullptr; if (SUCCEEDED(salidas->Item(i, &d))) { if (Fuente* f = abrirDispositivo(d, true, &pistas[0])) fuentes.push_back(f); d->Release(); } }
        if (salidas) salidas->Release();
    } else if (resto.rfind("proceso:", 0) == 0) {
        if (Fuente* f = abrirProceso((DWORD)strtoul(resto.c_str() + 8, nullptr, 10), &pistas[0])) fuentes.push_back(f); else return 3;
    } else if (resto != "ninguno") { fprintf(stderr, "--resto: sistema, proceso:<pid>, fichero:<wav> o ninguno\n"); return 1; }
    size_t nResto = fuentes.size();
    // canal 1: el micro («yo»)
    if (micro.rfind("fichero:", 0) == 0) {
        if (FuenteFichero* f = abrirFichero(micro.substr(8), &pistas[1])) ficheros.push_back(f); else return 3;
    } else if (micro != "ninguno") {
        IMMDevice* dev = nullptr;
        if (micro == "defecto") en->GetDefaultAudioEndpoint(eCapture, eConsole, &dev);
        else if (micro.rfind("id:", 0) == 0) {
            int nw = MultiByteToWideChar(CP_UTF8, 0, micro.c_str() + 3, -1, nullptr, 0); std::wstring w(nw, 0);
            MultiByteToWideChar(CP_UTF8, 0, micro.c_str() + 3, -1, &w[0], nw);
            DWORD estado = 0;
            if (SUCCEEDED(en->GetDevice(w.c_str(), &dev)) && (FAILED(dev->GetState(&estado)) || estado != DEVICE_STATE_ACTIVE)) { dev->Release(); dev = nullptr; }
        } else {
            IMMDeviceCollection* micros = nullptr; UINT nd = 0;
            if (SUCCEEDED(en->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, &micros))) micros->GetCount(&nd);
            for (UINT i = 0; i < nd && !dev; i++) { IMMDevice* d = nullptr; if (SUCCEEDED(micros->Item(i, &d))) { if (nombreDispositivo(d).find(micro) != std::string::npos) dev = d; else d->Release(); } }
            if (micros) micros->Release();
        }
        Fuente* f = dev ? abrirDispositivo(dev, false, &pistas[1]) : nullptr;
        if (dev) dev->Release();
        // sin micrófono se sigue (todo será «el resto»); el puente lo lee en el registro y se lo dice al móvil
        if (!f) fprintf(stderr, "AVISO: no puedo abrir el micrófono «%s»: sigo sin él\n", micro.c_str());
        else fuentes.push_back(f);
    }
    for (size_t i = 0; i < fuentes.size(); i++) fprintf(stderr, "%s: %s (%d Hz, %d canales)\n", i < nResto ? "Resto" : "Yo", fuentes[i]->nombre.c_str(), fuentes[i]->sr, fuentes[i]->canales);
    for (auto* f : ficheros) fprintf(stderr, "%s: %s (%.1f s)\n", f->pista == &pistas[0] ? "Resto" : "Yo", f->nombre.c_str(), f->m.size() / (double)SR);
    if (fuentes.empty() && ficheros.empty()) { fprintf(stderr, "FALLO: no hay nada que escuchar\n"); return 3; }

    Wav wavYo, wavTodo;
    if (!rutaYo.empty() && !wavYo.abrir(rutaYo.c_str())) { fprintf(stderr, "FALLO: no puedo crear %s\n", rutaYo.c_str()); return 3; }
    if (!rutaTodo.empty() && !wavTodo.abrir(rutaTodo.c_str())) { fprintf(stderr, "FALLO: no puedo crear %s\n", rutaTodo.c_str()); return 3; }
    bool graba = wavYo.f || wavTodo.f;

    WSADATA wsa; WSAStartup(MAKEWORD(2, 2), &wsa);
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in dir = {}; dir.sin_family = AF_INET; dir.sin_port = htons((u_short)puerto); inet_pton(AF_INET, "127.0.0.1", &dir.sin_addr);
    bool conectado = puerto > 0 && connect(s, (sockaddr*)&dir, sizeof dir) == 0;
    if (conectado) {
        int uno = 1; setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char*)&uno, sizeof uno);
        uint8_t cab[16]; uint32_t v = 2, fr = SR, c = 2;
        memcpy(cab, "N10A", 4); memcpy(cab + 4, &v, 4); memcpy(cab + 8, &fr, 4); memcpy(cab + 12, &c, 4);
        conectado = send(s, (const char*)cab, 16, 0) == 16;
    }
    if (!conectado && !graba) { fprintf(stderr, "FALLO: no conecta con 127.0.0.1:%d (¿adb forward?)\n", puerto); return 4; }
    if (conectado) fprintf(stderr, "Conectado con el móvil por 127.0.0.1:%d (dos canales: resto y yo)\n", puerto);
    else { fprintf(stderr, "Sin móvil: solo grabo\n"); g_envio_caido = true; }
    if (graba) fprintf(stderr, "Grabando en el portátil: %s\n", wavYo.f && wavTodo.f ? "mi voz y la conversación" : wavYo.f ? "mi voz" : "la conversación");

    ColaPaquetes cola; std::thread envio;
    if (conectado) envio = std::thread(hiloEnvioPaquetes, s, &cola);
    const uint64_t qpc0 = qpc100ns();
    for (auto* f : fuentes) f->hilo = std::thread(hiloFuente, f, qpc0);
    for (auto* f : ficheros) f->hilo = std::thread(hiloFichero, f, qpc0);

    const int64_t MARGEN = SR * 3 / 10;     // 300 ms para que lleguen los paquetes tardíos de todas las fuentes
    int64_t emitido = 0; std::vector<float> a, b; std::vector<int16_t> todo16(BLOQUE), yo16(BLOQUE);
    Nivel nivelResto, nivelYo; int seg = 0; bool avisadoCaida = false;
    auto t0 = std::chrono::steady_clock::now();
    auto aEntero = [](float x) -> int16_t { float v = x * 32767.0f; if (v > 32767) v = 32767; if (v < -32768) v = -32768; return (int16_t)std::lrint(v); };
    while (g_seguir) {
        if (evParar && WaitForSingleObject(evParar, 20) == WAIT_OBJECT_0) { fprintf(stderr, "Orden de parar\n"); break; }
        if (!evParar) std::this_thread::sleep_for(std::chrono::milliseconds(20));
        int64_t hasta = (int64_t)((qpc100ns() - qpc0) * (double)SR / 1e7) - MARGEN;
        while (emitido + BLOQUE <= hasta) {
            pistas[0].sacar(emitido + BLOQUE, a); pistas[1].sacar(emitido + BLOQUE, b);
            nivelResto.meter(a); nivelYo.meter(b);
            if (!g_envio_caido) {
                std::vector<uint8_t> p(12 + BLOQUE * 4); uint64_t pos = (uint64_t)emitido; uint32_t n = BLOQUE;
                memcpy(p.data(), &pos, 8); memcpy(p.data() + 8, &n, 4);
                int16_t* q = (int16_t*)(p.data() + 12);
                for (int i = 0; i < BLOQUE; i++) { q[2 * i] = aEntero(a[i]); q[2 * i + 1] = aEntero(b[i]); }
                cola.meter(std::move(p));
            }
            if (wavYo.f) { for (int i = 0; i < BLOQUE; i++) yo16[i] = aEntero(b[i]); wavYo.escribir(yo16.data(), BLOQUE); }
            if (wavTodo.f) { for (int i = 0; i < BLOQUE; i++) todo16[i] = aEntero(a[i] + b[i]); wavTodo.escribir(todo16.data(), BLOQUE); }
            emitido += BLOQUE;
        }
        if (g_envio_caido && !avisadoCaida && conectado) {
            avisadoCaida = true;
            if (!graba) { fprintf(stderr, "Sin móvil y sin grabar: termino\n"); break; }
            fprintf(stderr, "El móvil se desconectó: sigo grabando hasta la orden de parar\n");
        }
        double t = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if ((int)t > seg) {
            seg = (int)t;
            fprintf(stderr, "t=%4ds resto %s | yo %s | audio %.1f s | %s%s\n", seg, nivelResto.texto().c_str(), nivelYo.texto().c_str(),
                emitido / (double)SR, g_envio_caido ? "sin móvil" : "enviando", graba ? " | grabando" : "");
            if (wavYo.f) wavYo.cabecera(); if (wavTodo.f) wavTodo.cabecera();
        }
        if (t >= segundos) { fprintf(stderr, "Límite de tiempo\n"); break; }
    }
    g_seguir = false;
    for (auto* f : fuentes) { if (f->hilo.joinable()) f->hilo.join(); if (f->cc) f->cc->Release(); f->cli->Release(); if (f->evento) CloseHandle(f->evento); delete f; }
    for (auto* f : ficheros) { if (f->hilo.joinable()) f->hilo.join(); delete f; }
    wavYo.cerrar(); wavTodo.cerrar();
    cola.terminar(); if (envio.joinable()) envio.join();
    if (conectado) {
        shutdown(s, SD_SEND);
        char basura[64]; DWORD hastaT = GetTickCount() + 15000, to = 1000; setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char*)&to, sizeof to);
        while (!g_envio_caido && GetTickCount() < hastaT) { int n = recv(s, basura, sizeof basura, 0); if (n == 0) break; if (n < 0 && WSAGetLastError() != WSAETIMEDOUT) break; }
    }
    closesocket(s); WSACleanup(); en->Release(); CoUninitialize();
    fprintf(stderr, "Fin: %.1f s de audio%s, %llu paquetes descartados\n", emitido / (double)SR, graba ? " grabados" : "", (unsigned long long)cola.descartados);
    return 0;
}

// Los micrófonos del portátil, para elegir «yo» desde el móvil: una línea por micro, «* <id>\t<nombre>» para el
// predeterminado y «- <id>\t<nombre>» para los demás. El puente elige por el id (el nombre puede repetirse).
static int modoMicros() {
    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED); COMPROBAR(hr, "CoInitializeEx");
    IMMDeviceEnumerator* en = nullptr; IMMDeviceCollection* micros = nullptr; IMMDevice* def = nullptr; LPWSTR idDef = nullptr;
    hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en); COMPROBAR(hr, "MMDeviceEnumerator");
    if (SUCCEEDED(en->GetDefaultAudioEndpoint(eCapture, eConsole, &def))) def->GetId(&idDef);
    hr = en->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, &micros); COMPROBAR(hr, "EnumAudioEndpoints");
    UINT n = 0; micros->GetCount(&n);
    for (UINT i = 0; i < n; i++) {
        IMMDevice* d = nullptr; if (FAILED(micros->Item(i, &d))) continue;
        LPWSTR id = nullptr; d->GetId(&id);
        if (id) printf("%s %s\t%s\n", (idDef && !wcscmp(id, idDef)) ? "*" : "-", utf8(id).c_str(), nombreDispositivo(d).c_str());
        CoTaskMemFree(id); d->Release();
    }
    CoTaskMemFree(idDef); if (def) def->Release(); micros->Release(); en->Release(); CoUninitialize();
    return 0;
}

int main(int argc, char** argv) {
    SetConsoleOutputCP(CP_UTF8);
    if (argc >= 2 && !strcmp(argv[1], "sesiones")) return modoSesiones();
    if (argc >= 2 && !strcmp(argv[1], "micros")) return modoMicros();
    if (argc >= 3 && !strcmp(argv[2], "conversacion")) { SetConsoleCtrlHandler(alCtrlC, TRUE); return modoConversacion(argc, argv); }
    if (argc < 4) {
        fprintf(stderr, "uso: enviar_audio.exe <puerto> sistema <segundos> [grabacion.wav]\n"
                        "     enviar_audio.exe <puerto> proceso <pid> <segundos> [grabacion.wav]\n"
                        "     enviar_audio.exe sesiones\n"
                        "     enviar_audio.exe <puerto> ficheros <pausa_ms> <a.wav> [b.wav ...] [--guardar salida.wav]\n");
        return 1;
    }
    int puerto = atoi(argv[1]); std::string modo = argv[2];
    SetConsoleCtrlHandler(alCtrlC, TRUE);
    WSADATA wsa; WSAStartup(MAKEWORD(2, 2), &wsa);
    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in dir = {}; dir.sin_family = AF_INET; dir.sin_port = htons((u_short)puerto);
    inet_pton(AF_INET, "127.0.0.1", &dir.sin_addr);
    if (connect(s, (sockaddr*)&dir, sizeof dir) != 0) { fprintf(stderr, "FALLO: no conecta con 127.0.0.1:%d (¿adb forward?)\n", puerto); return 4; }
    int uno = 1; setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char*)&uno, sizeof uno);
    uint8_t cab[16]; uint32_t v = 1, f = SR, c = 1;
    memcpy(cab, "N10A", 4); memcpy(cab + 4, &v, 4); memcpy(cab + 8, &f, 4); memcpy(cab + 12, &c, 4);
    if (send(s, (const char*)cab, 16, 0) != 16) { fprintf(stderr, "FALLO al enviar la cabecera\n"); return 4; }
    fprintf(stderr, "Conectado con el móvil por 127.0.0.1:%d\n", puerto);

    Cola cola; Wav wav; Wav* pw = nullptr;
    std::thread envio(hiloEnvio, s, &cola);
    int r = 0;
    if (modo == "sistema") {
        if (argc >= 5) { if (!wav.abrir(argv[4])) { fprintf(stderr, "FALLO: no puedo crear %s\n", argv[4]); g_seguir = false; } else pw = &wav; }
        if (g_seguir) r = modoSistema(cola, pw, atof(argv[3]));
    } else if (modo == "proceso" && argc >= 5) {
        if (argc >= 6) { if (!wav.abrir(argv[5])) { fprintf(stderr, "FALLO: no puedo crear %s\n", argv[5]); g_seguir = false; } else pw = &wav; }
        if (g_seguir) r = modoProceso(cola, pw, (DWORD)strtoul(argv[3], nullptr, 10), atof(argv[4]));
    } else if (modo == "ficheros") {
        std::vector<std::string> rutas;
        for (int i = 4; i < argc; i++) {
            if (!strcmp(argv[i], "--guardar") && i + 1 < argc) { if (wav.abrir(argv[++i])) pw = &wav; }
            else rutas.push_back(argv[i]);
        }
        r = modoFicheros(cola, pw, atoi(argv[3]), rutas);
    } else { fprintf(stderr, "modo desconocido: %s\n", modo.c_str()); r = 1; }
    cola.terminar();
    envio.join();
    wav.cerrar();
    shutdown(s, SD_SEND);
    // espera a que el móvil termine y cierre (así no se corta el final)
    char basura[64]; DWORD hasta = GetTickCount() + 120000;
    DWORD to = 1000; setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char*)&to, sizeof to);
    while (GetTickCount() < hasta) { int n = recv(s, basura, sizeof basura, 0); if (n == 0) break; if (n < 0 && WSAGetLastError() != WSAETIMEDOUT) break; }
    closesocket(s); WSACleanup();
    fprintf(stderr, "Enviado: %.2f s, descartes %llu, cola máxima %.2f s%s\n", cola.posicion / (double)SR,
        (unsigned long long)cola.descartadas, cola.maxima / (double)SR, g_fallo_envio ? " (FALLO de envío)" : "");
    return r ? r : (g_fallo_envio ? 5 : 0);
}
