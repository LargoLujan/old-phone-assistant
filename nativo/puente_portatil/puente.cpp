// puente.cpp - el puente del portátil para la app «Old Phone Assistant» (antes «Note 10+ Mando», 7-12-2026).
//
// Se conecta a la app del móvil por el cable (o la depuración por WiFi), siempre a través de adb:
//   adb -s <serie> forward tcp:28651 localabstract:note10mando_control
// La app solo acepta conexiones que vengan de adb (uid 2000). Y el puente solo hace caso a la app de verdad:
// le manda un reto y la app tiene que contestar con HMAC-SHA256 de una clave que el puente genera y deja en
// la carpeta privada de la app por el cable (adb shell run-as, solo funciona con la app de depuración). Así otra
// app del móvil que se adelante a abrir el mismo nombre de socket no puede mandar órdenes.
//
// El móvil solo manda órdenes cerradas (verbo + identificador): nunca rutas, webs ni comandos. Lo que se puede
// abrir lo elige el usuario en apps.txt, aquí en el PC.
//
// Mensajes: 4 bytes (longitud, little-endian) + texto UTF-8. Del puente al móvil, JSON; del móvil al puente,
// palabras separadas por espacios ([a-z0-9_], máx. 24 cada una).
//
//   puente.exe            se queda funcionando sin ventana (registro en puente.log)
//   puente.exe --parar    para el que esté funcionando
//
// No usa nunca «adb kill-server» ni «forward --remove-all»: el asistente de la webcam usa el mismo adb.
//
// Transcripción (desde la 1.1.0): la app abre su socket «note10mando_audio» y pide «transcribir empezar
// navegador|teams|sistema». El puente pone el túnel (adb forward tcp:28650) y arranca enviar_audio.exe. Solo uno a
// la vez, y muere con el puente.
//
// Desde la 1.2.0 (8-12-2026) enviar_audio va en modo «conversacion»: dos canales, el resto (el programa elegido o
// todas las salidas) y el micrófono del portátil, que es siempre el usuario («Yo»). Qué micrófono se elige desde el
// móvil («micro elegir microN|defecto|ninguno», sobre la lista que manda el puente) y se guarda aquí, en
// micro.txt, por su id de Windows. Para parar, el puente da la orden por un evento con nombre (enviar_audio cierra
// sus ficheros y termina) y solo si no termina lo mata.
//
// Grabación (1.2.0, cambio de criterio pedido el 7-12: hasta la 1.1.0 nunca se grababa): si el móvil
// añade «grabar_yo» y/o «grabar_todo», enviar_audio guarda el micrófono y/o la mezcla en
// %LOCALAPPDATA%\Note10Mando\grabaciones. La grabación no depende del móvil: sigue si se cae el enlace, hasta
// «transcribir parar», «Parar la grabación» en la bandeja, parar el puente o 4 horas. Al terminar, el móvil manda
// la transcripción y el puente la guarda con su audio (ver «guardar la transcripción en el PC» y la bandeja).

// Desde la 1.3.0 (8-12-2026): la red del PC (WiFi con sus rayas o cable) y el modo de energía de Windows
// («energia eficiencia|equilibrado|rendimiento», una lista cerrada; el móvil nunca manda GUID).
//
// Desde la 1.4.0 (8-12-2026): el Monitor del PC (monitor.h). «monitor empezar» manda la ficha del equipo y después
// una muestra cada segundo (CPU, temperaturas, consumo, GPU, RAM, red, disco, batería y procesos) hasta «monitor
// parar» o hasta que se cae el enlace. Solo lee: sin administrador y sin escribir nada en el PC.
// También en la 1.4.0: «vista si|no». Mientras el móvil enseña la vista previa de su cámara, el puente pregunta al
// asistente cada 300 ms (si no, cada 2 s): desde que una app del PC pide la webcam, el asistente tarda unos 2 s en
// abrir la cámara del móvil, y la vista previa tiene que soltarla antes. El estado de la cámara solo se manda al
// móvil cuando cambia.
//
// Desde la 1.5.0 (8-12-2026): «activo si|no», mantener activo: que el portátil, quieto mientras se trabaja en otro
// equipo, no se bloquee ni se suspenda. Encendido, si el portátil lleva 50 s sin ratón ni teclado, el puente mueve el
// ratón 1 px y lo devuelve (el contador de inactividad de Windows vuelve a cero y el cursor se queda donde estaba;
// probado el 8-12) y pide a Windows que no apague la pantalla. Apagado al arrancar y no se guarda: se apaga con
// «activo no», desde la bandeja o al parar el puente. Con la sesión ya bloqueada no puede hacer nada. Úsalo solo en
// un equipo tuyo: no se salta ninguna política de bloqueo que ponga una organización.
//
// Desde la 1.6.0 (8-12-2026), las herramientas del PC, todas con órdenes cerradas:
//   «salida lista» y «salida elegir salidaN»: la salida de audio (altavoces, cascos...). El móvil ve salida0, salida1...
//       y el puente la pone como predeterminada para todo (IPolicyConfig, la interfaz que usan EarTrumpet y SoundSwitch).
//   «micro silencio si|no»: silencia o activa todos los micrófonos activos a la vez (así da igual cuál use Teams).
//   «pc bloquear»: LockWorkStation, como Win+L.
//   «diapo siguiente|anterior|empezar|actual|negro|salir»: Av Pág, Re Pág, F5, Mayús+F5, B y Esc a la ventana que esté
//       delante, como un mando de presentaciones.
//   «vscode lista» y «vscode abrir proyN»: los proyectos recientes de VS Code (carpetas y espacios de trabajo), del más
//       reciente al más antiguo. Se leen de su carpeta workspaceStorage, solo lectura (esta versión de VS Code ya no
//       guarda «history.recentlyOpenedPathsList» en state.vscdb; visto el 8-12). El móvil nunca manda rutas.
//
// Desde la 1.7.0 (9-12-2026), el fondo de la webcam y el 4K (ver la sección «fondo de la webcam y 4K»):
//   «camara fondo ninguno|desenfocar»: con «desenfocar» el puente arranca webcam_fondo.py, que sirve la webcam
//       «Note 10+» desde la app del móvil con el fondo desenfocado; con «ninguno», la webcam vuelve al asistente. Se
//       guarda en fondo.txt. Mientras hay fondo, «camara usar|dejar» van a webcam_fondo, no al asistente.
//   «camara 4k si|no»: si la cámara «Note 10+» ofrece 3840x2160 a Windows (C:\ProgramData\Note10Cam\ajustes.txt).
//   El mensaje «camara» lleva además, dentro de «datos»: «fondo», «webcam_fondo» (el estado con fondo) y «k4».
//
// Desde la 1.8.0 (9-12-2026, se pidió para «hacerla espectacular»):
//   «camara fondo reflex»: el fondo como el de una cámara réflex (desenfoque de disco, con las luces en círculos).
//   «camara efecto encuadre|cara|ruido si|no» y «camara efecto luz 0..100»: encuadre automático (el móvil sigue a la
//       persona con un recorte), exposición guiada por la cara, menos ruido y luz de relleno en la cara. Todo lo calcula
//       el móvil; con cualquiera encendido la webcam la sirve webcam_fondo.py (si no, el asistente, como siempre).
//       fondo.txt: la primera línea sigue siendo el fondo; debajo, los efectos (encuadre=1, luz=60...).
//   El mensaje «camara» lleva además «ayudante» (si lo lleva webcam_fondo) y «efectos».
//   EN DIRECTO: mientras una aplicación de Windows usa la webcam «Note 10+», el icono de la bandeja se pone rojo.
//   «chuleta editar»: abre chuleta.txt (en la carpeta del proyecto) en el Bloc de notas; el puente manda su texto al móvil
//       ({"t":"chuleta"}) al conectar y cada vez que se guarda, para el «Modo llamada» de la app.
//   «retorno empezar|parar|siguiente»: retorno.py manda al móvil, en pequeño, la ventana de la llamada de Teams (para
//       ver a quien habla justo debajo de la lente). «siguiente» pasa a la otra ventana de Teams. Para con el enlace.
//
// 1.8.4 (21-12-2026): vuelve solo SIN CABLE. El USB-C del Note está roto y, cada vez que el móvil se reinicia, la
//   depuración por WiFi de siempre (5555) se cierra. La app 1.0.3 enciende al arrancar la «Depuración inalámbrica»
//   de Android; si el puente no encuentra el Note, la busca en la red (mDNS de adb, solo el servicio con el número
//   de serie del Note: no recorre la red), se conecta (el portátil ya es de confianza: sin código), comprueba el
//   número de serie, vuelve a abrir el 5555 por ella y la suelta. El asistente sigue con el 5555 como siempre.
//   El cable roto a veces sale «medio vivo» (adb lo ve y no contesta): se le pide un «echo» antes de usarlo. Y si el
//   cable sí funciona tras un reinicio, por él se abre también el 5555, para que la WiFi esté lista si el cable falla.
// 1.8.3 (10-12-2026): «Mantener activo» se ve al encenderlo. El usuario lo encendió y, como el empujón de 1 px es
//   invisible y solo llega tras 50 s quieto, creyó que no funcionaba. Ahora, al encenderlo (desde el móvil o la
//   bandeja), el cursor hace un zigzag corto de 15 px que se ve, vuelve a su sitio y el contador de inactividad de
//   Windows se pone a cero en ese momento. Después sigue igual: 1 px cada vez que el portátil lleva 50 s sin uso.
// 1.8.2 (9-12-2026): vale en cualquier PC. Todo se busca junto al puente: el Python de los ayudantes es el del
//   paquete (python\python.exe) o, si no lo hay, el del asistente (webcam\.venv); las transcripciones van a
//   carpeta.txt o a %USERPROFILE%\Transcripciones.
// 1.8.1 (9-12-2026): el interruptor del 4K vale solo. Windows mantiene creada la fuente de la cámara entre una app y
//   otra y la fuente solo mira ajustes.txt al crearse, así que tras «camara 4k si|no» el puente quita la cámara de
//   Windows y la vuelve a poner en cuanto ninguna aplicación la está usando (nunca en mitad de una llamada).

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <bcrypt.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <shellapi.h>
#include <shlwapi.h>
#include <wincodec.h>
#include <mmdeviceapi.h>
#include <endpointvolume.h>
#include <tlhelp32.h>
#include <iphlpapi.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Networking.Connectivity.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <cwctype>
#include <map>
#include <mutex>
#include <regex>
#include <string>
#include <thread>
#include <vector>

#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "bcrypt.lib")
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "shlwapi.lib")
#pragma comment(lib, "windowscodecs.lib")
#pragma comment(lib, "user32.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "gdi32.lib")
#pragma comment(lib, "comdlg32.lib")
#pragma comment(lib, "iphlpapi.lib")
#pragma comment(lib, "windowsapp.lib")
#include <algorithm>

static const char* VERSION = "1.9.0";
static const uint16_t PUERTO_CONTROL = 28651;
static const wchar_t* SOCKET_CONTROL = L"localabstract:note10mando_control";
static const wchar_t* PAQUETE = L"es.note10.mando";

// ------------------------------------------------------------------ utilidades
static std::wstring g_dir;          // carpeta del exe
static std::wstring g_adb;          // adb.exe de scrcpy
static std::mutex g_logMx;
static std::atomic<bool> g_parar{false};
static HANDLE g_eventoParar = nullptr;

static std::string u8(const std::wstring& w) {
    if (w.empty()) return {};
    int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), nullptr, 0, nullptr, nullptr);
    std::string s(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), s.data(), n, nullptr, nullptr);
    return s;
}
static std::wstring ancho(const std::string& s) {
    if (s.empty()) return {};
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), nullptr, 0);
    std::wstring w(n, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), w.data(), n);
    return w;
}

static void log(const std::string& texto) {
    std::lock_guard<std::mutex> g(g_logMx);
    SYSTEMTIME t; GetLocalTime(&t);
    char cab[40];
    snprintf(cab, sizeof cab, "[%04d-%02d-%02d %02d:%02d:%02d] ", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond);
    std::wstring ruta = g_dir + L"\\puente.log";
    FILE* f = _wfopen(ruta.c_str(), L"ab");
    if (f) { fputs(cab, f); fputs(texto.c_str(), f); fputs("\r\n", f); fclose(f); }
}

static std::string hex(const uint8_t* p, size_t n) {
    static const char* d = "0123456789abcdef";
    std::string s; s.reserve(n * 2);
    for (size_t i = 0; i < n; i++) { s += d[p[i] >> 4]; s += d[p[i] & 15]; }
    return s;
}
static bool desdeHex(const std::string& s, std::vector<uint8_t>& out) {
    if (s.size() % 2) return false;
    out.clear();
    for (size_t i = 0; i < s.size(); i += 2) {
        auto v = [](char c) -> int { return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1; };
        int a = v(s[i]), b = v(s[i + 1]);
        if (a < 0 || b < 0) return false;
        out.push_back((uint8_t)(a * 16 + b));
    }
    return true;
}
static std::string aleatorioHex(size_t n) {
    std::vector<uint8_t> b(n);
    BCryptGenRandom(nullptr, b.data(), (ULONG)n, BCRYPT_USE_SYSTEM_PREFERRED_RNG);
    return hex(b.data(), n);
}
static std::string hmacHex(const std::vector<uint8_t>& clave, const std::string& msg) {
    BCRYPT_ALG_HANDLE alg = nullptr; BCRYPT_HASH_HANDLE h = nullptr;
    uint8_t out[32] = {};
    if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG) == 0) {
        if (BCryptCreateHash(alg, &h, nullptr, 0, (PUCHAR)clave.data(), (ULONG)clave.size(), 0) == 0) {
            BCryptHashData(h, (PUCHAR)msg.data(), (ULONG)msg.size(), 0);
            BCryptFinishHash(h, out, 32, 0);
            BCryptDestroyHash(h);
        }
        BCryptCloseAlgorithmProvider(alg, 0);
    }
    return hex(out, 32);
}
static bool igualesSeguro(const std::string& a, const std::string& b) {
    if (a.size() != b.size()) return false;
    unsigned char d = 0;
    for (size_t i = 0; i < a.size(); i++) d |= (unsigned char)(a[i] ^ b[i]);
    return d == 0;
}

static std::string jsonTexto(const std::string& s) {
    std::string r = "\"";
    for (unsigned char c : s) {
        switch (c) {
            case '"': r += "\\\""; break;
            case '\\': r += "\\\\"; break;
            case '\n': r += "\\n"; break;
            case '\r': r += "\\r"; break;
            case '\t': r += "\\t"; break;
            default:
                if (c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); r += b; }
                else r += (char)c;
        }
    }
    return r + "\"";
}

static std::string base64(const std::string& in) {
    static const char* t = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string r; r.reserve((in.size() + 2) / 3 * 4);
    size_t i = 0;
    for (; i + 2 < in.size(); i += 3) {
        uint32_t v = ((uint8_t)in[i] << 16) | ((uint8_t)in[i + 1] << 8) | (uint8_t)in[i + 2];
        r += t[v >> 18]; r += t[(v >> 12) & 63]; r += t[(v >> 6) & 63]; r += t[v & 63];
    }
    if (i + 1 == in.size()) {
        uint32_t v = (uint8_t)in[i] << 16;
        r += t[v >> 18]; r += t[(v >> 12) & 63]; r += "==";
    } else if (i + 2 == in.size()) {
        uint32_t v = ((uint8_t)in[i] << 16) | ((uint8_t)in[i + 1] << 8);
        r += t[v >> 18]; r += t[(v >> 12) & 63]; r += t[(v >> 6) & 63]; r += '=';
    }
    return r;
}

static bool palabraValida(const std::string& p) {
    if (p.empty() || p.size() > 24) return false;
    for (char c : p) if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
    return true;
}
static std::vector<std::string> trocear(const std::string& s) {
    std::vector<std::string> r; std::string cur;
    for (char c : s) { if (c == ' ') { if (!cur.empty()) r.push_back(cur); cur.clear(); } else cur += c; }
    if (!cur.empty()) r.push_back(cur);
    return r;
}
static std::string recortar(const std::string& s) {
    size_t a = s.find_first_not_of(" \t\r\n"), b = s.find_last_not_of(" \t\r\n");
    return a == std::string::npos ? std::string() : s.substr(a, b - a + 1);
}

#include "monitor.h"   // el Monitor del PC (1.4.0): usa u8(), jsonTexto() y recortar()

// ------------------------------------------------------------------ procesos (adb)
struct Salida { DWORD codigo = (DWORD)-1; std::string texto; };

// Ejecuta sin ventana y recoge la salida. Lee mientras el proceso vive y no espera al final del tubo: si adb
// arranca su servidor, ese hereda el tubo y no lo cierra nunca.
static bool ejecutar(const std::wstring& linea, const std::string& entrada, Salida& r, DWORD msMax = 15000) {
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE outR = nullptr, outW = nullptr, inR = nullptr, inW = nullptr;
    if (!CreatePipe(&outR, &outW, &sa, 0)) return false;
    SetHandleInformation(outR, HANDLE_FLAG_INHERIT, 0);
    if (!CreatePipe(&inR, &inW, &sa, 0)) { CloseHandle(outR); CloseHandle(outW); return false; }
    SetHandleInformation(inW, HANDLE_FLAG_INHERIT, 0);
    STARTUPINFOW si{}; si.cb = sizeof si; si.dwFlags = STARTF_USESTDHANDLES;
    si.hStdOutput = outW; si.hStdError = outW; si.hStdInput = inR;
    PROCESS_INFORMATION pi{};
    std::wstring cmd = linea;
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi);
    CloseHandle(outW); CloseHandle(inR);
    if (!ok) { CloseHandle(outR); CloseHandle(inW); return false; }
    if (!entrada.empty()) { DWORD n = 0; WriteFile(inW, entrada.data(), (DWORD)entrada.size(), &n, nullptr); }
    CloseHandle(inW);
    ULONGLONG t0 = GetTickCount64();
    char buf[4096];
    bool fin = false;
    while (true) {
        DWORD hay = 0;
        while (PeekNamedPipe(outR, nullptr, 0, nullptr, &hay, nullptr) && hay) {
            DWORD n = 0;
            if (!ReadFile(outR, buf, std::min<DWORD>(hay, sizeof buf), &n, nullptr) || !n) break;
            r.texto.append(buf, n);
        }
        if (fin) break;
        if (WaitForSingleObject(pi.hProcess, 20) == WAIT_OBJECT_0) { fin = true; continue; }
        if (GetTickCount64() - t0 > msMax) { TerminateProcess(pi.hProcess, 1); fin = true; }
    }
    GetExitCodeProcess(pi.hProcess, &r.codigo);
    CloseHandle(pi.hProcess); CloseHandle(pi.hThread); CloseHandle(outR);
    return true;
}

static bool adb(const std::wstring& args, Salida& r, const std::string& entrada = {}, DWORD msMax = 15000) {
    return ejecutar(L"\"" + g_adb + L"\" " + args, entrada, r, msMax);
}

// 1.8.4: la «Depuración inalámbrica» (TLS) sale en adb como «ip:puerto» con un puerto que no es el 5555, o como
// «adb-<serie>-xxxx._adb-tls-connect._tcp» si adb se conectó solo por mDNS (sin «:», no es el cable).
static bool esInalambrica(const std::string& serie) {
    if (serie.find("._adb-tls-connect") != std::string::npos) return true;
    size_t p = serie.rfind(':');
    return p != std::string::npos && serie.substr(p + 1) != "5555";
}
static int preferencia(const std::string& serie) {   // 0 cable, 1 WiFi de siempre (5555), 2 inalámbrica
    if (esInalambrica(serie)) return 2;
    return (serie.find(':') == std::string::npos && serie.rfind("adb-", 0) != 0) ? 0 : 1;
}

// 1.8.4: el USB-C roto deja a veces el cable «medio vivo»: Windows y adb lo ven («device») pero no contesta a nada
// (visto el 21-12 tras reiniciar el móvil: el puente se quedó 11 min atascado en él). Antes de usar el cable se le
// pide un «echo» con 6 s de plazo; si no contesta, se aparta 5 min y se sigue por la WiFi. Al reabrir el 5555 por la
// inalámbrica se reinicia el adb del móvil y el cable atascado desaparece de adb (comprobado), y el asistente también
// pasa a la WiFi.
static bool cableResponde(const std::string& serie) {
    static std::string apartado;
    static ULONGLONG apartadoHasta = 0;
    if (serie == apartado && GetTickCount64() < apartadoHasta) return false;
    Salida r;
    bool ok = adb(L"-s " + ancho(serie) + L" shell echo ok", r, {}, 6000) && r.codigo == 0 && recortar(r.texto) == "ok";
    if (ok) { apartado.clear(); return true; }
    if (serie != apartado || apartadoHasta == 0) log("El cable del móvil aparece pero no contesta (" + serie + "): lo dejo y sigo por la WiFi.");
    apartado = serie; apartadoHasta = GetTickCount64() + 300000;
    return false;
}

// ------------------------------------------------------------------ el móvil (1.9.0: cualquier Android con la app)
// Vale cualquier Android que tenga la app instalada, pero solo uno: el «móvil del puente». Su número de serie
// (ro.serialno) se adopta la primera vez que aparece POR CABLE con la app (o lo deja emparejar_wifi.ps1 tras vincularlo
// sin cable) y se guarda en movil.txt, junto al puente. Por la red (5555 o depuración inalámbrica) solo se acepta ese
// móvil: el puente nunca se conecta a otro aparato de la WiFi. Un cable con otro móvil con la app = móvil nuevo.
static std::string g_serieMovil;

static bool serieValida(const std::string& s) {
    if (s.size() < 4 || s.size() > 64) return false;
    for (char c : s) if (!isalnum((unsigned char)c) && c != '.' && c != '_' && c != '-') return false;
    return true;
}

static void cargarSerieMovil() {
    FILE* f = _wfopen((g_dir + L"\\movil.txt").c_str(), L"rb");
    if (!f) return;
    char b[80] = {}; size_t n = fread(b, 1, 79, f); fclose(f);
    std::string s = recortar(std::string(b, n));
    if (serieValida(s)) g_serieMovil = s;
}

static void guardarSerieMovil(const std::string& s) {
    FILE* f = _wfopen((g_dir + L"\\movil.txt").c_str(), L"wb");
    if (!f) return;
    fwrite(s.data(), 1, s.size(), f); fclose(f);
}

// El número de serie que dice el propio móvil (vale para cualquier forma de conexión).
static std::string serieDe(const std::wstring& serie) {
    Salida r;
    if (!adb(L"-s " + serie + L" shell getprop ro.serialno", r, {}, 8000) || r.codigo != 0) return {};
    std::string s = recortar(r.texto);
    return serieValida(s) ? s : std::string();
}

// ¿Tiene la app? (pm path). Lo sabido se recuerda: lo bueno 10 min, lo malo 2 min (por si la instala ahora).
static bool tieneLaApp(const std::wstring& serie) {
    static std::map<std::wstring, std::pair<bool, ULONGLONG>> visto;
    auto it = visto.find(serie);
    if (it != visto.end() && GetTickCount64() - it->second.second < (it->second.first ? 600000ULL : 120000ULL))
        return it->second.first;
    Salida r;
    bool si = adb(L"-s " + serie + L" shell pm path " + PAQUETE, r, {}, 8000) && r.codigo == 0 &&
              recortar(r.texto).rfind("package:", 0) == 0;
    if (!si && (it == visto.end() || it->second.first))
        log("Hay un Android conectado (" + u8(serie) + ") sin la app Old Phone Assistant: no lo uso.");
    visto[serie] = {si, GetTickCount64()};
    return si;
}

// ¿Es el móvil del puente? Sin móvil adoptado, ninguno lo es por la red.
static bool esElMovil(const std::wstring& serie) {
    return !g_serieMovil.empty() && serieDe(serie) == g_serieMovil;
}

// El móvil entre los aparatos de adb: mejor el cable (si contesta), luego la WiFi de siempre, luego la inalámbrica.
// Por cable vale cualquier Android con la app (y si no es el adoptado, pasa a serlo); por la red, solo el adoptado.
static std::wstring buscarNote() {
    Salida r;
    if (!adb(L"devices -l", r, {}, 10000)) return {};
    std::vector<std::string> series;
    size_t i = 0;
    while (i < r.texto.size()) {
        size_t j = r.texto.find('\n', i);
        std::string l = r.texto.substr(i, j == std::string::npos ? std::string::npos : j - i);
        i = j == std::string::npos ? r.texto.size() : j + 1;
        if (l.find(" device ") == std::string::npos) continue;
        series.push_back(l.substr(0, l.find_first_of(" \t")));
    }
    std::stable_sort(series.begin(), series.end(), [](const std::string& a, const std::string& b) { return preferencia(a) < preferencia(b); });
    for (const std::string& s : series) {
        std::wstring w = ancho(s);
        if (preferencia(s) == 0) {
            if (!cableResponde(s) || !tieneLaApp(w)) continue;
            std::string sn = serieDe(w);
            if (sn.empty()) continue;
            if (sn != g_serieMovil) {
                log(g_serieMovil.empty() ? "Móvil adoptado por el cable (" + sn + "); se guarda en movil.txt."
                                         : "Otro móvil con la app por el cable (" + sn + "): pasa a ser el del puente.");
                g_serieMovil = sn;
                guardarSerieMovil(sn);
            }
            return w;
        }
        if (esElMovil(w) && tieneLaApp(w)) return w;
    }
    return {};
}

// ------------------------------------------------------------------ clave del enlace
static std::atomic<DWORD> g_esperaExtra{0};
static std::vector<uint8_t> g_clave;
static std::string g_claveHex;

static bool cargarClave() {
    wchar_t* local = nullptr;
    if (FAILED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &local))) return false;
    std::wstring dir = std::wstring(local) + L"\\Note10Mando";
    CoTaskMemFree(local);
    CreateDirectoryW(dir.c_str(), nullptr);
    std::wstring ruta = dir + L"\\enlace.clave";
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (f) {
        char b[80] = {}; size_t n = fread(b, 1, 64, f); fclose(f);
        std::string s(b, n);
        if (n == 64 && desdeHex(s, g_clave)) { g_claveHex = s; return true; }
    }
    g_claveHex = aleatorioHex(32);
    desdeHex(g_claveHex, g_clave);
    f = _wfopen(ruta.c_str(), L"wb");
    if (!f) return false;
    fwrite(g_claveHex.data(), 1, g_claveHex.size(), f); fclose(f);
    log("Clave nueva del enlace creada (no se enseña).");
    return true;
}

// Deja la clave en la carpeta privada de la app (solo la app de depuración lo permite). Va por la entrada
// estándar de adb, no por la línea de órdenes.
static bool darClaveALaApp(const std::wstring& serie) {
    Salida r;
    // todo en un solo argumento para que las comillas simples lleguen al shell del móvil
    bool ok = adb(L"-s " + serie + L" shell \"run-as es.note10.mando sh -c 'umask 077; cat > /data/user/0/es.note10.mando/files/enlace.clave'\"",
                  r, g_claveHex, 15000);
    if (!ok || r.codigo != 0 || !recortar(r.texto).empty()) {
        log("No pude dejar la clave en la app (run-as): " + recortar(r.texto).substr(0, 200));
        g_esperaExtra = 20000;   // no insistir cada segundo
        return false;
    }
    log("Clave dejada en la carpeta privada de la app.");
    return true;
}

// ------------------------------------------------------------------ apps (apps.txt) e iconos
struct App { std::string id, nombre; std::wstring destino; std::string iconoB64; };

static std::string iconoPng(const std::wstring& appId, int lado) {
    std::string png;
    IShellItemImageFactory* fab = nullptr;
    std::wstring ruta = L"shell:AppsFolder\\" + appId;
    // Programas de escritorio sin acceso propio («{carpeta conocida}\ruta\programa.exe»): el icono del propio .exe sale
    // grande; el del menú Inicio, pequeño y enmarcado (pasaba con SSMS).
    size_t cierre = appId.find(L"}\\");
    if (!appId.empty() && appId[0] == L'{' && cierre != std::wstring::npos) {
        GUID kf{}; PWSTR base = nullptr;
        if (SUCCEEDED(CLSIDFromString(appId.substr(0, cierre + 1).c_str(), &kf)) && SUCCEEDED(SHGetKnownFolderPath(kf, 0, nullptr, &base))) {
            std::wstring real = std::wstring(base) + appId.substr(cierre + 1);
            if (GetFileAttributesW(real.c_str()) != INVALID_FILE_ATTRIBUTES) ruta = real;
        }
        if (base) CoTaskMemFree(base);
    }
    HBITMAP bmp = nullptr; HICON hicono = nullptr;
    if (ruta.rfind(L"shell:", 0) != 0) {
        // el icono del .exe al tamaño pedido, sacado de sus recursos (sin el marco que pone el Explorador)
        UINT idIcono = 0;
        if (PrivateExtractIconsW(ruta.c_str(), 0, lado, lado, &hicono, &idIcono, 1, 0) != 1) hicono = nullptr;
    }
    if (!hicono) {
        if (FAILED(SHCreateItemFromParsingName(ruta.c_str(), nullptr, IID_PPV_ARGS(&fab)))) return png;
        SIZE sz{lado, lado};
        HRESULT hr = fab->GetImage(sz, SIIGBF_ICONONLY | SIIGBF_BIGGERSIZEOK, &bmp);
        fab->Release();
        if (FAILED(hr) || !bmp) return png;
    }
    IWICImagingFactory* wic = nullptr; IWICBitmap* wb = nullptr; IWICFormatConverter* conv = nullptr;
    IWICBitmapEncoder* enc = nullptr; IWICBitmapFrameEncode* fr = nullptr; IStream* st = nullptr;
    do {
        if (FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&wic)))) break;
        if (hicono ? FAILED(wic->CreateBitmapFromHICON(hicono, &wb)) : FAILED(wic->CreateBitmapFromHBITMAP(bmp, nullptr, WICBitmapUsePremultipliedAlpha, &wb))) break;
        if (FAILED(wic->CreateFormatConverter(&conv))) break;
        if (FAILED(conv->Initialize(wb, GUID_WICPixelFormat32bppBGRA, WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom))) break;
        st = SHCreateMemStream(nullptr, 0);
        if (!st) break;
        if (FAILED(wic->CreateEncoder(GUID_ContainerFormatPng, nullptr, &enc))) break;
        if (FAILED(enc->Initialize(st, WICBitmapEncoderNoCache))) break;
        if (FAILED(enc->CreateNewFrame(&fr, nullptr)) || FAILED(fr->Initialize(nullptr))) break;
        UINT w = 0, h = 0; conv->GetSize(&w, &h);
        fr->SetSize(w, h);
        WICPixelFormatGUID pf = GUID_WICPixelFormat32bppBGRA;
        fr->SetPixelFormat(&pf);
        if (FAILED(fr->WriteSource(conv, nullptr)) || FAILED(fr->Commit()) || FAILED(enc->Commit())) break;
        STATSTG stat{}; st->Stat(&stat, STATFLAG_NONAME);
        png.resize((size_t)stat.cbSize.QuadPart);
        LARGE_INTEGER cero{}; st->Seek(cero, STREAM_SEEK_SET, nullptr);
        ULONG leidos = 0; st->Read(png.data(), (ULONG)png.size(), &leidos);
        png.resize(leidos);
    } while (false);
    if (fr) fr->Release(); if (enc) enc->Release(); if (st) st->Release();
    if (conv) conv->Release(); if (wb) wb->Release(); if (wic) wic->Release();
    if (bmp) DeleteObject(bmp);
    if (hicono) DestroyIcon(hicono);
    return png;
}

static std::vector<App> leerApps() {
    std::vector<App> apps;
    std::wstring ruta = g_dir + L"\\apps.txt";
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (!f) { log("Falta apps.txt"); return apps; }
    std::string todo; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0) todo.append(b, n);
    fclose(f);
    if (todo.size() >= 3 && (uint8_t)todo[0] == 0xEF) todo.erase(0, 3);   // BOM
    size_t i = 0;
    while (i < todo.size()) {
        size_t j = todo.find('\n', i);
        std::string l = recortar(todo.substr(i, j == std::string::npos ? std::string::npos : j - i));
        i = j == std::string::npos ? todo.size() : j + 1;
        if (l.empty() || l[0] == '#') continue;
        size_t p1 = l.find('|'), p2 = p1 == std::string::npos ? p1 : l.find('|', p1 + 1);
        if (p2 == std::string::npos) continue;
        size_t p3 = l.find('|', p2 + 1);   // 4.ª columna opcional (1.3.0): un .png propio en la carpeta iconos
        App a;
        a.id = recortar(l.substr(0, p1));
        a.nombre = recortar(l.substr(p1 + 1, p2 - p1 - 1));
        a.destino = ancho(recortar(l.substr(p2 + 1, p3 == std::string::npos ? std::string::npos : p3 - p2 - 1)));
        std::string iconoPropio = p3 == std::string::npos ? "" : recortar(l.substr(p3 + 1));
        if (!palabraValida(a.id) || a.nombre.empty() || a.destino.empty() || apps.size() >= 40) continue;
        bool repetida = false;
        for (auto& o : apps) repetida |= o.id == a.id;
        if (repetida) continue;
        if (!iconoPropio.empty()) {
            // solo un nombre de fichero .png dentro de «iconos» (nada de rutas), y no más de 256 KB
            bool nombreOk = iconoPropio.size() <= 40 && iconoPropio.find_first_of("\\/:") == std::string::npos &&
                            iconoPropio.size() > 4 && iconoPropio.compare(iconoPropio.size() - 4, 4, ".png") == 0;
            FILE* fi = nombreOk ? _wfopen((g_dir + L"\\iconos\\" + ancho(iconoPropio)).c_str(), L"rb") : nullptr;
            if (fi) {
                std::string png; char bi[8192]; size_t ni;
                while ((ni = fread(bi, 1, sizeof bi, fi)) > 0 && png.size() <= 262144) png.append(bi, ni);
                fclose(fi);
                if (png.size() > 8 && png.size() <= 262144 && png.compare(1, 3, "PNG") == 0) a.iconoB64 = base64(png);
            }
            if (a.iconoB64.empty()) log("No pude usar el icono «" + iconoPropio + "» de " + a.id + " (debe ser un .png de la carpeta iconos).");
        } else if (a.destino.rfind(L"https://", 0) != 0) {
            std::string png = iconoPng(a.destino, 128);
            if (!png.empty()) a.iconoB64 = base64(png);
        }
        apps.push_back(a);
    }
    return apps;
}

static bool abrirApp(const App& a) {
    std::wstring archivo = a.destino.rfind(L"https://", 0) == 0 ? a.destino : L"shell:AppsFolder\\" + a.destino;
    SHELLEXECUTEINFOW sei{}; sei.cbSize = sizeof sei;
    sei.fMask = SEE_MASK_NOASYNC | SEE_MASK_FLAG_NO_UI;
    sei.lpVerb = L"open"; sei.lpFile = archivo.c_str(); sei.nShow = SW_SHOWNORMAL;
    return ShellExecuteExW(&sei) != FALSE;
}

// ------------------------------------------------------------------ volumen y teclas multimedia
static IAudioEndpointVolume* volumenAltavoz() {
    IMMDeviceEnumerator* en = nullptr; IMMDevice* dev = nullptr; IAudioEndpointVolume* vol = nullptr;
    if (SUCCEEDED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&en)))) {
        if (SUCCEEDED(en->GetDefaultAudioEndpoint(eRender, eConsole, &dev))) {
            dev->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr, (void**)&vol);
            dev->Release();
        }
        en->Release();
    }
    return vol;
}
static bool leerVolumen(int& nivel, bool& silencio) {
    IAudioEndpointVolume* v = volumenAltavoz();
    if (!v) return false;
    float f = 0; BOOL m = FALSE;
    v->GetMasterVolumeLevelScalar(&f); v->GetMute(&m);
    v->Release();
    nivel = (int)(f * 100.0f + 0.5f); silencio = m != FALSE;
    return true;
}
static void ponerVolumen(int nivel) {
    IAudioEndpointVolume* v = volumenAltavoz();
    if (!v) return;
    nivel = std::max(0, std::min(100, nivel));
    v->SetMasterVolumeLevelScalar(nivel / 100.0f, nullptr);
    if (nivel > 0) v->SetMute(FALSE, nullptr);
    v->Release();
}
static void cambiarSilencio() {
    IAudioEndpointVolume* v = volumenAltavoz();
    if (!v) return;
    BOOL m = FALSE; v->GetMute(&m); v->SetMute(!m, nullptr);
    v->Release();
}
static void tecla(WORD vk) {
    INPUT in[2] = {};
    in[0].type = INPUT_KEYBOARD; in[0].ki.wVk = vk;
    in[1] = in[0]; in[1].ki.dwFlags = KEYEVENTF_KEYUP;
    SendInput(2, in, sizeof(INPUT));
}

// ------------------------------------------------------------------ conexión con la app
class Conexion {
public:
    Conexion(SOCKET s, std::wstring serie) : s_(s), serie_(std::move(serie)) {}
    ~Conexion() { closesocket(s_); }

    bool enviar(const std::string& msg) {
        std::lock_guard<std::mutex> g(envMx_);
        uint32_t n = (uint32_t)msg.size();
        uint8_t cab[4] = {(uint8_t)n, (uint8_t)(n >> 8), (uint8_t)(n >> 16), (uint8_t)(n >> 24)};
        return mandarTodo((const char*)cab, 4) && mandarTodo(msg.data(), (int)msg.size());
    }
    // false si se cerró o pasó el tiempo
    bool recibir(std::string& msg, uint32_t max = 4096) {
        uint8_t cab[4];
        if (!leerTodo((char*)cab, 4)) return false;
        uint32_t n = cab[0] | (cab[1] << 8) | (cab[2] << 16) | ((uint32_t)cab[3] << 24);
        if (n > max) return false;   // antes de comprobar la clave, solo órdenes cortas; después, la transcripción (hasta 4 MB)
        msg.assign(n, '\0');
        return n == 0 || leerTodo(msg.data(), (int)n);
    }
    void tiempoLectura(DWORD ms) { setsockopt(s_, SOL_SOCKET, SO_RCVTIMEO, (const char*)&ms, sizeof ms); }
    void cerrar() { shutdown(s_, SD_BOTH); }
    const std::wstring& serie() const { return serie_; }

private:
    bool mandarTodo(const char* p, int n) {
        while (n > 0) { int k = send(s_, p, n, 0); if (k <= 0) return false; p += k; n -= k; }
        return true;
    }
    bool leerTodo(char* p, int n) {
        while (n > 0) { int k = recv(s_, p, n, 0); if (k <= 0) return false; p += k; n -= k; }
        return true;
    }
    SOCKET s_;
    std::wstring serie_;
    std::mutex envMx_;
};

static std::string mensajeApps(const std::vector<App>& apps) {
    std::string m = "{\"t\":\"apps\",\"lista\":[";
    for (size_t i = 0; i < apps.size(); i++) {
        if (i) m += ",";
        m += "{\"id\":" + jsonTexto(apps[i].id) + ",\"nombre\":" + jsonTexto(apps[i].nombre) +
             ",\"web\":" + (apps[i].destino.rfind(L"https://", 0) == 0 ? "true" : "false");
        if (!apps[i].iconoB64.empty()) m += ",\"icono\":\"" + apps[i].iconoB64 + "\"";
        m += "}";
    }
    return m + "]}";
}

static std::string nombreEquipo() {
    wchar_t b[256]; DWORD n = 256;
    return GetComputerNameW(b, &n) ? u8(std::wstring(b, n)) : std::string("portátil");
}

static std::string audioActual();
static bool grabandoAhora();
static std::vector<std::wstring> pendientes();

// ------------------------------------------------------------------ modo de energía (1.3.0)
// El «Modo de energía» de Configuración de Windows. Su API no está documentada pero es la que usa Configuración
// (powrprof.dll, desde Windows 10 1709). Comprobado el 8-12 en este portátil sin administrador.
static const GUID MODO_EFICIENCIA = {0x961cc777, 0x2547, 0x4f9d, {0x81, 0x74, 0x7d, 0x86, 0x18, 0x1b, 0x8a, 0x7a}};
static const GUID MODO_RENDIMIENTO = {0xded574b5, 0x45a0, 0x4f42, {0x87, 0x37, 0x46, 0x34, 0x5c, 0x09, 0xc2, 0x38}};
typedef DWORD(WINAPI* FnLeerModo)(GUID*);
typedef DWORD(WINAPI* FnPonerModo)(GUID);

static HMODULE powrprof() { static HMODULE m = LoadLibraryW(L"powrprof.dll"); return m; }

static std::string modoEnergia() {
    static auto leer = (FnLeerModo)(powrprof() ? GetProcAddress(powrprof(), "PowerGetEffectiveOverlayScheme") : nullptr);
    GUID g{};
    if (!leer || leer(&g) != 0) return "";
    if (IsEqualGUID(g, MODO_EFICIENCIA)) return "eficiencia";
    if (IsEqualGUID(g, MODO_RENDIMIENTO)) return "rendimiento";
    if (IsEqualGUID(g, GUID{})) return "equilibrado";
    return "otro";
}

static bool ponerModoEnergia(const std::string& modo) {
    static auto poner = (FnPonerModo)(powrprof() ? GetProcAddress(powrprof(), "PowerSetActiveOverlayScheme") : nullptr);
    if (!poner) return false;
    GUID g{};
    if (modo == "eficiencia") g = MODO_EFICIENCIA;
    else if (modo == "rendimiento") g = MODO_RENDIMIENTO;
    else if (modo != "equilibrado") return false;
    return poner(g) == 0 && modoEnergia() == modo;
}

// ------------------------------------------------------------------ la red del PC (1.3.0)
// Cable si hay una tarjeta Ethernet física conectada (las de la VPN o Hyper-V son virtuales y no cuentan); si no,
// la WiFi conectada con sus rayas (0 a 5, de WinRT: no pide permiso de ubicación porque no lee el nombre de la red).
// Se llama desde el hilo del latido, que tiene COM iniciado (multihilo), como pide WinRT.
static std::string mensajeRed() {
    std::string tipo = "ninguna"; int barras = -1;
    PMIB_IF_TABLE2 t = nullptr;
    if (GetIfTable2(&t) == NO_ERROR && t) {
        for (ULONG i = 0; i < t->NumEntries; i++) {
            const MIB_IF_ROW2& r = t->Table[i];
            if (r.Type == IF_TYPE_ETHERNET_CSMACD && r.InterfaceAndOperStatusFlags.HardwareInterface &&
                !r.InterfaceAndOperStatusFlags.FilterInterface && r.OperStatus == IfOperStatusUp &&
                r.MediaConnectState == MediaConnectStateConnected) { tipo = "cable"; break; }
        }
        FreeMibTable(t);
    }
    if (tipo != "cable") {
        try {
            using namespace winrt::Windows::Networking::Connectivity;
            for (auto const& p : NetworkInformation::GetConnectionProfiles()) {
                if (!p.IsWlanConnectionProfile() || p.GetNetworkConnectivityLevel() == NetworkConnectivityLevel::None) continue;
                tipo = "wifi";
                auto b = p.GetSignalBars();
                barras = b ? (int)b.Value() : -1;
                break;
            }
        } catch (...) {}
    }
    return "{\"t\":\"red\",\"tipo\":\"" + tipo + "\",\"barras\":" + std::to_string(barras) + "}";
}

// ------------------------------------------------------------------ herramientas del PC (1.6.0)
static const PROPERTYKEY CLAVE_NOMBRE = {{0xa45c254e, 0xdf1c, 0x4efd, {0x80, 0x20, 0x67, 0xd1, 0x46, 0xa8, 0x50, 0xe0}}, 14};   // PKEY_Device_FriendlyName
static const PROPERTYKEY CLAVE_FORMA = {{0x1da5d803, 0xd492, 0x4edd, {0x8c, 0x23, 0xe0, 0xc0, 0xff, 0xee, 0x7f, 0x0e}}, 0};    // PKEY_AudioEndpoint_FormFactor

// «salida3» con prefijo «salida» y una lista de 5 -> 3. Solo cifras, como mucho dos.
static bool indiceLista(const std::string& s, const char* pref, size_t n, size_t& k) {
    size_t lp = strlen(pref);
    if (s.size() <= lp || s.size() > lp + 2 || s.compare(0, lp, pref) != 0) return false;
    for (size_t i = lp; i < s.size(); i++) if (!isdigit((unsigned char)s[i])) return false;
    k = (size_t)atoi(s.c_str() + lp);
    return k < n;
}

struct SalidaAudio { std::wstring id; std::string nombre, tipo; };

static std::string tipoSalida(UINT forma) {
    switch (forma) {   // EndpointFormFactor
        case 1: return "altavoz";
        case 3: return "cascos";
        case 5: case 6: return "auriculares";   // con micrófono
        case 7: case 8: case 9: return "pantalla";   // HDMI, DisplayPort, S/PDIF
        default: return "otro";
    }
}

static void datosDispositivo(IMMDevice* d, std::string& nombre, UINT& forma) {
    forma = 10;
    IPropertyStore* ps = nullptr;
    if (FAILED(d->OpenPropertyStore(STGM_READ, &ps))) return;
    PROPVARIANT v; PropVariantInit(&v);
    if (SUCCEEDED(ps->GetValue(CLAVE_NOMBRE, &v)) && v.vt == VT_LPWSTR && v.pwszVal) nombre = u8(v.pwszVal);
    PropVariantClear(&v);
    if (SUCCEEDED(ps->GetValue(CLAVE_FORMA, &v)) && v.vt == VT_UI4) forma = v.ulVal;
    PropVariantClear(&v);
    ps->Release();
}

static std::vector<SalidaAudio> leerSalidas(std::wstring& actual) {
    std::vector<SalidaAudio> v; actual.clear();
    IMMDeviceEnumerator* en = nullptr;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&en)))) return v;
    IMMDevice* def = nullptr;
    if (SUCCEEDED(en->GetDefaultAudioEndpoint(eRender, eConsole, &def))) {
        LPWSTR id = nullptr;
        if (SUCCEEDED(def->GetId(&id))) { actual = id; CoTaskMemFree(id); }
        def->Release();
    }
    IMMDeviceCollection* col = nullptr;
    if (SUCCEEDED(en->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &col))) {
        UINT n = 0; col->GetCount(&n);
        for (UINT i = 0; i < n && v.size() < 10; i++) {
            IMMDevice* d = nullptr;
            if (FAILED(col->Item(i, &d))) continue;
            LPWSTR id = nullptr;
            if (SUCCEEDED(d->GetId(&id))) {
                SalidaAudio s; s.id = id; CoTaskMemFree(id);
                UINT forma = 10; datosDispositivo(d, s.nombre, forma); s.tipo = tipoSalida(forma);
                if (s.nombre.empty()) s.nombre = "Salida " + std::to_string(i + 1);
                v.push_back(s);
            }
            d->Release();
        }
        col->Release();
    }
    en->Release();
    return v;
}

static std::string mensajeSalidas(const std::vector<SalidaAudio>& v, const std::wstring& actual) {
    std::string m = "{\"t\":\"salidas\",\"lista\":[", elegida;
    for (size_t i = 0; i < v.size(); i++) {
        std::string id = "salida" + std::to_string(i);
        m += (i ? ",{\"id\":\"" : "{\"id\":\"") + id + "\",\"nombre\":" + jsonTexto(v[i].nombre) + ",\"tipo\":\"" + v[i].tipo + "\"}";
        if (v[i].id == actual) elegida = id;
    }
    return m + "],\"actual\":\"" + elegida + "\"}";
}

// IPolicyConfig: interfaz sin documentar de Windows; es la única forma de cambiar la salida predeterminada (la usan
// EarTrumpet y SoundSwitch). El orden de los métodos importa; aquí solo se llama a SetDefaultEndpoint (los formatos
// van como void*: no se usan).
MIDL_INTERFACE("f8679f50-850a-41cf-9c72-430f290290c8") IPolicyConfig : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE GetMixFormat(PCWSTR, void**) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetDeviceFormat(PCWSTR, INT, void**) = 0;
    virtual HRESULT STDMETHODCALLTYPE ResetDeviceFormat(PCWSTR) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDeviceFormat(PCWSTR, void*, void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetProcessingPeriod(PCWSTR, INT, PINT64, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetProcessingPeriod(PCWSTR, PINT64) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetShareMode(PCWSTR, void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetShareMode(PCWSTR, void*) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetPropertyValue(PCWSTR, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetPropertyValue(PCWSTR, const PROPERTYKEY&, PROPVARIANT*) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetDefaultEndpoint(PCWSTR, ERole) = 0;
    virtual HRESULT STDMETHODCALLTYPE SetEndpointVisibility(PCWSTR, INT) = 0;
};
class DECLSPEC_UUID("870af99c-171d-4f9e-af0d-e63df40c2bc9") CPolicyConfigClient;

// La predeterminada para todo: sonidos, multimedia y comunicaciones (Teams con «Predeterminado» la sigue).
static bool ponerSalida(const std::wstring& id) {
    IPolicyConfig* pc = nullptr;
    if (FAILED(CoCreateInstance(__uuidof(CPolicyConfigClient), nullptr, CLSCTX_ALL, __uuidof(IPolicyConfig), (void**)&pc))) return false;
    bool ok = true;
    for (ERole r : {eConsole, eMultimedia, eCommunications}) ok &= SUCCEEDED(pc->SetDefaultEndpoint(id.c_str(), r));
    pc->Release();
    return ok;
}

// Nombre y tipo de la salida que suena ahora (va en el estado de cada segundo).
static void salidaActual(std::string& nombre, std::string& tipo) {
    IMMDeviceEnumerator* en = nullptr; IMMDevice* d = nullptr;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&en)))) return;
    if (SUCCEEDED(en->GetDefaultAudioEndpoint(eRender, eConsole, &d))) {
        UINT forma = 10; datosDispositivo(d, nombre, forma); tipo = tipoSalida(forma);
        d->Release();
    }
    en->Release();
}

// Silenciar el micrófono: todos los activos a la vez. poner: -1 solo mira, 0 quita, 1 pone. Devuelve 1 si están todos
// silenciados, 0 si alguno no, -1 si no hay micrófonos.
static int microsSilencio(int poner) {
    IMMDeviceEnumerator* en = nullptr; int todos = -1;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&en)))) return -1;
    IMMDeviceCollection* col = nullptr;
    if (SUCCEEDED(en->EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE, &col))) {
        UINT n = 0; col->GetCount(&n);
        for (UINT i = 0; i < n; i++) {
            IMMDevice* d = nullptr; IAudioEndpointVolume* vol = nullptr;
            if (FAILED(col->Item(i, &d))) continue;
            if (SUCCEEDED(d->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr, (void**)&vol))) {
                if (poner >= 0) vol->SetMute(poner ? TRUE : FALSE, nullptr);
                BOOL m = FALSE; vol->GetMute(&m);
                todos = (todos == -1 ? 1 : todos) & (m ? 1 : 0);
                vol->Release();
            }
            d->Release();
        }
        col->Release();
    }
    en->Release();
    return todos;
}

// Una tecla (con Mayús si hace falta) a la ventana que esté delante. Av Pág y Re Pág van como teclas extendidas,
// las del bloque de flechas (si no, con Bloq Num podrían llegar como el 3 y el 9 del teclado numérico).
static void teclaPresentacion(WORD vk, bool mayus) {
    INPUT in[4] = {}; UINT n = 0;
    DWORD ext = (vk == VK_NEXT || vk == VK_PRIOR) ? KEYEVENTF_EXTENDEDKEY : 0;
    if (mayus) { in[n].type = INPUT_KEYBOARD; in[n].ki.wVk = VK_SHIFT; n++; }
    in[n].type = INPUT_KEYBOARD; in[n].ki.wVk = vk; in[n].ki.dwFlags = ext; n++;
    in[n] = in[n - 1]; in[n].ki.dwFlags = ext | KEYEVENTF_KEYUP; n++;
    if (mayus) { in[n].type = INPUT_KEYBOARD; in[n].ki.wVk = VK_SHIFT; in[n].ki.dwFlags = KEYEVENTF_KEYUP; n++; }
    SendInput(n, in, sizeof(INPUT));
}

// VS Code: proyectos recientes. Cada carpeta de %APPDATA%\Code\User\workspaceStorage es un proyecto abierto alguna vez:
// su workspace.json dice cuál («folder» o «workspace») y su state.vscdb cambia cada vez que se usa, así que su fecha
// da el orden.
struct Proyecto { std::wstring ruta; std::string nombre, detalle; bool espacio = false; };

static std::string desescaparJson(const std::string& s) {
    std::string r;
    for (size_t i = 0; i < s.size(); i++) {
        if (s[i] != '\\' || i + 1 >= s.size()) { r += s[i]; continue; }
        char c = s[++i];
        if (c == 'u' && i + 4 < s.size()) {
            unsigned cp = (unsigned)strtoul(s.substr(i + 1, 4).c_str(), nullptr, 16); i += 4;
            wchar_t w[2] = {(wchar_t)cp, 0}; r += u8(w);
        } else r += c == 'n' ? '\n' : c == 't' ? '\t' : c;
    }
    return r;
}

// file:///c%3A/Proyectos/web -> C:\Proyectos\web; file://servidor/recurso -> \\servidor\recurso. Lo demás (remotos), vacío.
static std::wstring rutaDeUri(const std::string& uri) {
    if (uri.rfind("file://", 0) != 0) return L"";
    std::string s;
    for (size_t i = 7; i < uri.size(); i++) {
        if (uri[i] == '%' && i + 2 < uri.size() && isxdigit((unsigned char)uri[i + 1]) && isxdigit((unsigned char)uri[i + 2])) {
            s += (char)strtol(uri.substr(i + 1, 2).c_str(), nullptr, 16); i += 2;
        } else s += uri[i];
    }
    std::wstring w = ancho(s);
    if (w.size() >= 3 && w[0] == L'/' && iswalpha(w[1]) && w[2] == L':') { w = w.substr(1); w[0] = towupper(w[0]); }
    else if (!w.empty() && w[0] != L'/') w = L"//" + w;
    else return L"";
    for (auto& c : w) if (c == L'/') c = L'\\';
    while (w.size() > 3 && w.back() == L'\\') w.pop_back();
    return w;
}

static std::wstring carpetaConocida(REFKNOWNFOLDERID id) {
    PWSTR p = nullptr; std::wstring r;
    if (SUCCEEDED(SHGetKnownFolderPath(id, 0, nullptr, &p))) r = p;
    CoTaskMemFree(p);
    return r;
}

// El valor de texto de una clave en un JSON pequeño («"folder": "file:///..."», con o sin espacios); vacío si no está.
static std::string valorJson(const std::string& j, const char* clave) {
    std::string k = std::string("\"") + clave + "\"";
    size_t i = j.find(k);
    if (i == std::string::npos) return {};
    i += k.size();
    while (i < j.size() && isspace((unsigned char)j[i])) i++;
    if (i >= j.size() || j[i] != ':') return {};
    i++;
    while (i < j.size() && isspace((unsigned char)j[i])) i++;
    if (i >= j.size() || j[i] != '"') return {};
    size_t ini = ++i;
    while (i < j.size() && j[i] != '"') i += j[i] == '\\' ? 2 : 1;
    return i < j.size() ? desescaparJson(j.substr(ini, i - ini)) : std::string();
}

static std::string leerPequeno(const std::wstring& ruta) {
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (!f) return {};
    char b[8192]; size_t n = fread(b, 1, sizeof b, f); fclose(f);
    return std::string(b, n);
}

static std::vector<Proyecto> leerProyectos() {
    struct Visto { std::wstring ruta; bool espacio; ULONGLONG cuando; };
    std::vector<Visto> vistos;
    std::wstring base = carpetaConocida(FOLDERID_RoamingAppData) + L"\\Code\\User", sinTitulo = base + L"\\Workspaces\\";
    WIN32_FIND_DATAW fd;
    HANDLE h = FindFirstFileW((base + L"\\workspaceStorage\\*").c_str(), &fd);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) || fd.cFileName[0] == L'.') continue;
            std::wstring dir = base + L"\\workspaceStorage\\" + fd.cFileName;
            std::string j = leerPequeno(dir + L"\\workspace.json");
            std::string uri = valorJson(j, "folder");
            bool espacio = uri.empty();
            if (espacio) uri = valorJson(j, "workspace");
            std::wstring r = rutaDeUri(uri);
            if (r.empty()) continue;   // remotos, o una ventana vacía
            if (espacio && _wcsnicmp(r.c_str(), sinTitulo.c_str(), sinTitulo.size()) == 0) continue;   // espacios «sin título» de VS Code
            WIN32_FILE_ATTRIBUTE_DATA a{};
            ULONGLONG cuando = 0;
            if (GetFileAttributesExW((dir + L"\\state.vscdb").c_str(), GetFileExInfoStandard, &a) ||
                GetFileAttributesExW((dir + L"\\workspace.json").c_str(), GetFileExInfoStandard, &a))
                cuando = ((ULONGLONG)a.ftLastWriteTime.dwHighDateTime << 32) | a.ftLastWriteTime.dwLowDateTime;
            vistos.push_back({r, espacio, cuando});
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }
    std::sort(vistos.begin(), vistos.end(), [](const Visto& x, const Visto& y) { return x.cuando > y.cuando; });
    std::vector<Proyecto> v;
    for (auto& s : vistos) {
        if (v.size() >= 12) break;
        if (GetFileAttributesW(s.ruta.c_str()) == INVALID_FILE_ATTRIBUTES) continue;   // ya no existe
        bool repetido = false;
        for (auto& p : v) repetido |= _wcsicmp(p.ruta.c_str(), s.ruta.c_str()) == 0;
        if (repetido) continue;
        Proyecto p; p.ruta = s.ruta; p.espacio = s.espacio;
        size_t barra = s.ruta.find_last_of(L'\\');
        std::wstring nom = barra == std::wstring::npos ? s.ruta : s.ruta.substr(barra + 1), padre = barra == std::wstring::npos ? L"" : s.ruta.substr(0, barra);
        if (p.espacio) { size_t pto = nom.rfind(L".code-workspace"); if (pto != std::wstring::npos && pto > 0) nom.resize(pto); }
        p.nombre = u8(nom.empty() ? s.ruta : nom); p.detalle = u8(padre);
        v.push_back(p);
    }
    return v;
}

static std::string mensajeProyectos(const std::vector<Proyecto>& v) {
    std::string m = "{\"t\":\"vscode\",\"lista\":[";
    for (size_t i = 0; i < v.size(); i++)
        m += (i ? ",{\"id\":\"proy" : "{\"id\":\"proy") + std::to_string(i) + "\",\"nombre\":" + jsonTexto(v[i].nombre) +
             ",\"detalle\":" + jsonTexto(v[i].detalle) + ",\"espacio\":" + (v[i].espacio ? "true" : "false") + "}";
    return m + "]}";
}

static bool abrirProyecto(const Proyecto& p) {
    std::wstring exe = carpetaConocida(FOLDERID_LocalAppData) + L"\\Programs\\Microsoft VS Code\\Code.exe";
    if (GetFileAttributesW(exe.c_str()) == INVALID_FILE_ATTRIBUTES) exe = carpetaConocida(FOLDERID_ProgramFiles) + L"\\Microsoft VS Code\\Code.exe";
    if (GetFileAttributesW(exe.c_str()) == INVALID_FILE_ATTRIBUTES) return false;
    std::wstring args = L"\"" + p.ruta + (p.ruta.back() == L'\\' ? L"\\\"" : L"\"");   // «C:\» sin que la barra escape la comilla
    SHELLEXECUTEINFOW sei{}; sei.cbSize = sizeof sei;
    sei.fMask = SEE_MASK_NOASYNC | SEE_MASK_FLAG_NO_UI;
    sei.lpVerb = L"open"; sei.lpFile = exe.c_str(); sei.lpParameters = args.c_str(); sei.nShow = SW_SHOWNORMAL;
    return ShellExecuteExW(&sei) != FALSE;
}

// ------------------------------------------------------------------ mantener activo (1.5.0)
static std::atomic<bool> g_activo{false};
static std::atomic<unsigned> g_movimientos{0};   // los de esta vez que se encendió (para el registro)

static DWORD inactivoMs() {
    LASTINPUTINFO l{}; l.cbSize = sizeof l;
    return GetLastInputInfo(&l) ? GetTickCount() - l.dwTime : 0;
}

// 1 px a la derecha y otro a la izquierda; si el cursor no ha vuelto a su sitio (en un borde de la pantalla), se pone
// donde estaba.
static bool moverRaton() {
    POINT antes{}, despues{};
    bool hay = GetCursorPos(&antes) != 0;
    INPUT in[2] = {};
    in[0].type = INPUT_MOUSE; in[0].mi.dx = 1; in[0].mi.dwFlags = MOUSEEVENTF_MOVE;
    in[1] = in[0]; in[1].mi.dx = -1;
    UINT n = SendInput(2, in, sizeof(INPUT));
    Sleep(40);
    if (hay && GetCursorPos(&despues) && (despues.x != antes.x || despues.y != antes.y)) SetCursorPos(antes.x, antes.y);
    return n == 2;
}

// 1.8.3: al encender, un zigzag que se ve (con SetCursorPos, exacto aunque Windows acelere el ratón) y vuelta al
// sitio; luego el empujón de siempre, que es el que pone a cero el contador de inactividad. En su propio hilo para no
// parar el enlace (tarda medio segundo).
static void saludoRaton() {
    POINT o{};
    if (GetCursorPos(&o)) {
        const int x[] = {15, -15, 15, -15, 0};
        for (int d : x) { SetCursorPos(o.x + d, o.y); Sleep(90); }
        SetCursorPos(o.x, o.y);
    }
    if (moverRaton()) g_movimientos++;
}

static void cambiarActivo(bool on, const char* desde) {
    if (g_activo.exchange(on) == on) return;
    if (on) {
        g_movimientos = 0; log(std::string("Mantener activo: encendido desde ") + desde + ".");
        std::thread(saludoRaton).detach();
    }
    else log(std::string("Mantener activo: apagado desde ") + desde + " (" + std::to_string(g_movimientos.load()) + " movimientos).");
}

// Un hilo propio: SetThreadExecutionState vale mientras vive el hilo que lo pidió.
static void hiloActivo() {
    bool puesto = false;
    for (;;) {
        bool salir = WaitForSingleObject(g_eventoParar, 5000) != WAIT_TIMEOUT;
        bool on = g_activo && !salir;
        if (on != puesto) {
            SetThreadExecutionState(on ? (ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED) : ES_CONTINUOUS);
            puesto = on;
        }
        if (salir) break;
        if (on && inactivoMs() >= 50000 && moverRaton()) g_movimientos++;
    }
    if (g_activo) log("Mantener activo: apagado al parar el puente (" + std::to_string(g_movimientos.load()) + " movimientos).");
}

static std::string mensajeEstado() {
    int nivel = -1; bool silencio = false;
    leerVolumen(nivel, silencio);
    std::string salida, tipo;
    salidaActual(salida, tipo);
    int micro = microsSilencio(-1);
    return "{\"t\":\"estado\",\"salida\":" + jsonTexto(salida) + ",\"salida_tipo\":\"" + tipo + "\",\"micro_silencio\":" +
           (micro == 1 ? "true" : "false") + ",\"hay_micro\":" + (micro >= 0 ? "true" : "false") + ",\"volumen\":" + std::to_string(nivel) + ",\"silencio\":" + (silencio ? "true" : "false") +
           ",\"audio\":" + jsonTexto(audioActual()) + ",\"grabando\":" + (grabandoAhora() ? "true" : "false") +
           ",\"pendientes\":" + std::to_string(pendientes().size()) + ",\"energia\":" + jsonTexto(modoEnergia()) +
           ",\"activo\":" + (g_activo ? "true" : "false") + "}";
}

// ------------------------------------------------------------------ el asistente de la webcam (sin tocarlo)
// Su página local: http://127.0.0.1:8797/t/<clave>/ (estado y acciones, lo mismo que usa su página). La clave
// se lee de asistente_ajustes.json y no sale de aquí: ni al móvil ni al registro.
static const uint16_t PUERTO_ASISTENTE = 8797;
static SOCKET conectarLocal(uint16_t puerto);

static std::string clavePagina() {
    std::wstring ruta = g_dir + L"\\..\\..\\asistente_ajustes.json";
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (!f) return {};
    std::string t; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0 && t.size() < 65536) t.append(b, n);
    fclose(f);
    size_t i = t.find("\"clave\"");
    if (i == std::string::npos || (i = t.find(':', i)) == std::string::npos || (i = t.find('"', i)) == std::string::npos) return {};
    size_t j = t.find('"', i + 1);
    if (j == std::string::npos) return {};
    std::string c = t.substr(i + 1, j - i - 1);
    for (char ch : c) if (!(isalnum((unsigned char)ch) || ch == '-' || ch == '_')) return {};
    return c;
}

// Devuelve el código HTTP (0 si el asistente no contesta) y deja el cuerpo en «respuesta».
static int pedirAsistente(bool post, const std::string& cuerpo, std::string& respuesta, DWORD msMax) {
    respuesta.clear();
    std::string clave = clavePagina();
    if (clave.empty()) return 0;
    SOCKET s = conectarLocal(PUERTO_ASISTENTE);
    if (s == INVALID_SOCKET) return 0;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char*)&msMax, sizeof msMax);
    std::string req = std::string(post ? "POST" : "GET") + " /t/" + clave + "/" + (post ? "" : "estado") +
        " HTTP/1.1\r\nHost: 127.0.0.1:8797\r\nConnection: close\r\n";
    if (post) req += "Content-Type: application/json\r\nX-Note10: 1\r\nContent-Length: " + std::to_string(cuerpo.size()) + "\r\n";
    req += "\r\n" + cuerpo;
    const char* q = req.data(); int falta = (int)req.size();
    while (falta > 0) { int k = send(s, q, falta, 0); if (k <= 0) break; q += k; falta -= k; }
    std::string todo; char b[8192]; int k;
    while ((k = recv(s, b, sizeof b, 0)) > 0 && todo.size() < (1 << 20)) todo.append(b, k);
    closesocket(s);
    int codigo = 0;
    if (todo.rfind("HTTP/1.", 0) == 0 && todo.size() > 12) codigo = atoi(todo.c_str() + 9);
    size_t cuerpoEn = todo.find("\r\n\r\n");
    if (cuerpoEn != std::string::npos) respuesta = todo.substr(cuerpoEn + 4);
    if (respuesta.find(clave) != std::string::npos) respuesta.clear();   // por si acaso: la clave nunca sale
    return codigo;
}

static std::string mensajeCamara();   // en la sección del fondo de la webcam (1.7.0)

// ------------------------------------------------------------------ transcripción: el sonido del portátil al móvil
static const uint16_t PUERTO_AUDIO = 28650;
static const wchar_t* SOCKET_AUDIO = L"localabstract:note10mando_audio";
static std::mutex g_audioMx;
static HANDLE g_audioProc = nullptr;     // enviar_audio.exe en marcha (uno como mucho)
static HANDLE g_audioParar = nullptr;    // su evento de «para» (enviar_audio --evento-parar)
static bool g_audioGraba = false;        // está grabando en el portátil (--grabar-yo / --grabar-todo)
static std::string g_audioOrigen;
static HANDLE g_trabajo = nullptr;       // objeto de trabajo: si el puente muere, enviar_audio también

static std::wstring exeAudio() { return g_dir + L"\\..\\audio_portatil\\enviar_audio.exe"; }

// con g_audioMx cogido
static void olvidarAudioMuerto() {
    if (g_audioProc && WaitForSingleObject(g_audioProc, 0) == WAIT_OBJECT_0) {
        CloseHandle(g_audioProc); g_audioProc = nullptr; g_audioOrigen.clear(); g_audioGraba = false;
        if (g_audioParar) { CloseHandle(g_audioParar); g_audioParar = nullptr; }
    }
}

static std::string audioActual() {
    std::lock_guard<std::mutex> g(g_audioMx);
    olvidarAudioMuerto();
    return g_audioOrigen;
}

// Le da la orden de parar (cierra bien sus ficheros) y espera; solo si no termina en 8 s, lo mata.
static void pararAudioYa() {
    std::lock_guard<std::mutex> g(g_audioMx);
    if (!g_audioProc) return;
    if (g_audioParar) SetEvent(g_audioParar);
    if (WaitForSingleObject(g_audioProc, 8000) == WAIT_TIMEOUT) {
        TerminateProcess(g_audioProc, 1); WaitForSingleObject(g_audioProc, 3000);
        log("enviar_audio no paró con la orden: lo he parado a la fuerza.");
    }
    CloseHandle(g_audioProc); g_audioProc = nullptr; g_audioOrigen.clear(); g_audioGraba = false;
    if (g_audioParar) { CloseHandle(g_audioParar); g_audioParar = nullptr; }
}

// Le da la orden de parar y no espera; si a los graciaMs sigue, se para a la fuerza.
static void pararAudioLuego(DWORD graciaMs) {
    HANDLE h = nullptr;
    {
        std::lock_guard<std::mutex> g(g_audioMx);
        olvidarAudioMuerto();
        if (g_audioParar) SetEvent(g_audioParar);
        if (g_audioProc) DuplicateHandle(GetCurrentProcess(), g_audioProc, GetCurrentProcess(), &h, 0, FALSE, DUPLICATE_SAME_ACCESS);
    }
    if (!h) return;
    std::thread([h, graciaMs] {
        if (WaitForSingleObject(h, graciaMs) == WAIT_TIMEOUT) { TerminateProcess(h, 1); log("enviar_audio no terminó solo: lo he parado."); }
        CloseHandle(h);
    }).detach();
}

// Los micrófonos del portátil (de «enviar_audio micros»). El móvil los ve como micro0, micro1...: nunca manda el id.
struct Micro { std::string id, nombre; bool defecto = false; };

static bool idValido(const std::string& id) {
    if (id.empty() || id.size() > 200) return false;
    for (char c : id) if (!(isalnum((unsigned char)c) || c == '{' || c == '}' || c == '.' || c == '-')) return false;
    return true;
}

static std::vector<Micro> leerMicros() {
    std::vector<Micro> v; Salida r;
    if (!ejecutar(L"\"" + exeAudio() + L"\" micros", {}, r, 8000)) return v;
    size_t i = 0;
    while (i < r.texto.size() && v.size() < 10) {
        size_t j = r.texto.find('\n', i);
        std::string l = recortar(r.texto.substr(i, j == std::string::npos ? std::string::npos : j - i));
        i = j == std::string::npos ? r.texto.size() : j + 1;
        size_t tab = l.find('\t');
        if (l.size() < 4 || (l[0] != '*' && l[0] != '-') || l[1] != ' ' || tab == std::string::npos) continue;
        Micro m; m.defecto = l[0] == '*'; m.id = l.substr(2, tab - 2); m.nombre = recortar(l.substr(tab + 1));
        if (idValido(m.id)) v.push_back(m);
    }
    return v;
}

// Lo elegido: «defecto» (el predeterminado de Windows), «ninguno» o el id de un micrófono.
static std::string microGuardado() {
    FILE* f = _wfopen((g_dir + L"\\micro.txt").c_str(), L"rb");
    if (!f) return "defecto";
    char b[256] = {}; size_t n = fread(b, 1, sizeof b - 1, f); fclose(f);
    std::string s = recortar(std::string(b, n));
    return s == "ninguno" || idValido(s) ? s : "defecto";
}
static void guardarMicro(const std::string& s) {
    FILE* f = _wfopen((g_dir + L"\\micro.txt").c_str(), L"wb");
    if (f) { fputs(s.c_str(), f); fclose(f); }
}

static std::string mensajeMicros(const std::vector<Micro>& v) {
    std::string g = microGuardado(), elegido = g == "ninguno" ? "ninguno" : "defecto";
    std::string m = "{\"t\":\"micros\",\"lista\":[";
    for (size_t i = 0; i < v.size(); i++) {
        if (i) m += ",";
        m += "{\"id\":\"micro" + std::to_string(i) + "\",\"nombre\":" + jsonTexto(v[i].nombre) + ",\"defecto\":" + (v[i].defecto ? "true" : "false") + "}";
        if (v[i].id == g) elegido = "micro" + std::to_string(i);
    }
    return m + "],\"elegido\":\"" + elegido + "\"}";
}

struct Proc { DWORD padre; std::wstring nombre; };

static std::map<DWORD, Proc> procesos() {
    std::map<DWORD, Proc> m;
    HANDLE h = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (h == INVALID_HANDLE_VALUE) return m;
    PROCESSENTRY32W e{}; e.dwSize = sizeof e;
    if (Process32FirstW(h, &e)) do {
        std::wstring n = e.szExeFile;
        for (auto& ch : n) ch = (wchar_t)towlower(ch);
        m[e.th32ProcessID] = {e.th32ParentProcessID, n};
    } while (Process32NextW(h, &e));
    CloseHandle(h);
    return m;
}

// El antepasado más alto de pid (él incluido) cuyo programa está en la lista; 0 si ninguno.
static DWORD raizDe(const std::map<DWORD, Proc>& m, DWORD pid, const std::vector<std::wstring>& nombres) {
    DWORD mejor = 0;
    for (int i = 0; i < 64 && pid; i++) {
        auto it = m.find(pid);
        if (it == m.end()) break;
        for (auto& n : nombres) if (it->second.nombre == n) { mejor = pid; break; }
        if (it->second.padre == pid) break;
        pid = it->second.padre;
    }
    return mejor;
}

// Qué proceso escuchar. Puede haber varios árboles del mismo programa (el 7-12 había dos Edge: el del usuario y uno
// sin ventana de otro programa, y además Opera): gana el que está sonando de verdad en cualquier salida (lo dice
// «enviar_audio sesiones»); si no suena ninguno, el árbol con más procesos (no el primero de la lista: el 7-12,
// con todo callado, salió Opera en vez de Edge).
static DWORD elegirProceso(const std::vector<std::wstring>& nombres, std::wstring& nombre) {
    auto m = procesos();
    DWORD mejor = 0; double puntos = -90;   // por debajo de -90 dBFS es silencio
    Salida r;
    if (ejecutar(L"\"" + exeAudio() + L"\" sesiones", {}, r, 8000)) {
        size_t i = 0;
        while (i < r.texto.size()) {
            size_t j = r.texto.find('\n', i);
            std::string l = r.texto.substr(i, j == std::string::npos ? std::string::npos : j - i);
            i = j == std::string::npos ? r.texto.size() : j + 1;
            unsigned long pid = 0; char nom[260] = {}, est[32] = {}; float pico = -120;
            if (sscanf(l.c_str(), "pid %lu %259s %31s pico %f", &pid, nom, est, &pico) != 4 || !pid) continue;
            DWORD raiz = raizDe(m, (DWORD)pid, nombres);
            if (!raiz || strcmp(est, "activa") != 0) continue;
            if (pico > puntos) { puntos = pico; mejor = raiz; }
        }
    }
    if (!mejor) {
        std::map<DWORD, int> tam;
        for (auto& par : m) { DWORD raiz = raizDe(m, par.first, nombres); if (raiz) tam[raiz]++; }
        int maxi = 0;
        for (auto& par : tam) if (par.second > maxi) { maxi = par.second; mejor = par.first; }
    }
    if (mejor) nombre = m[mejor].nombre;
    return mejor;
}

static std::string nombreBonito(const std::wstring& exe) {
    static const std::pair<const wchar_t*, const char*> t[] = {{L"msedge.exe", "Edge"}, {L"chrome.exe", "Chrome"},
        {L"opera.exe", "Opera"}, {L"firefox.exe", "Firefox"}, {L"brave.exe", "Brave"}, {L"ms-teams.exe", "Teams"}};
    for (auto& p : t) if (exe == p.first) return p.second;
    return u8(exe);
}

// ------------------------------------------------------------------ grabación en el portátil y contexto (1.2.0)
// Si el móvil lo pide («grabar_yo», «grabar_todo»), enviar_audio graba en la carpeta
// %LOCALAPPDATA%\Note10Mando\grabaciones\<aaaammdd-hhmmss> (yo.wav: solo el micrófono; todo.wav: la mezcla). Ahí se quedan hasta que llega la
// transcripción del móvil y se guardan juntas, con el mismo nombre. Nunca en OneDrive: llevan voces de otros.
// El contexto del nombre es el título de la ventana que suena (la reunión de Teams, el vídeo de YouTube).
static bool escribirFichero(const std::wstring& ruta, const std::string& datos);   // más abajo
static std::wstring leerTextoW(const std::wstring& ruta, size_t max);

struct SesionPc { std::wstring dir; FILETIME inicio{}; std::string origen, contexto; bool yo = false, todo = false; };
static std::mutex g_sesionMx;
static SesionPc g_sesion;              // la última que se empezó

static std::wstring dirBase() {
    wchar_t* local = nullptr; std::wstring d;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &local))) { d = std::wstring(local) + L"\\Note10Mando"; CoTaskMemFree(local); }
    return d;
}

static bool grabandoAhora() {
    std::lock_guard<std::mutex> g(g_audioMx);
    olvidarAudioMuerto();
    return g_audioProc && g_audioGraba;
}

// «Vídeo - YouTube y 3 páginas más - Personal: Microsoft Edge» → «Vídeo - YouTube»
static std::wstring limpiarTitulo(std::wstring t) {
    t.erase(std::remove(t.begin(), t.end(), L'​'), t.end());
    static const wchar_t* productos[] = {L"Microsoft Edge", L"Google Chrome", L"Opera", L"Mozilla Firefox", L"Brave", L"Microsoft Teams"};
    for (int vuelta = 0; vuelta < 4; vuelta++) {
        size_t a = t.rfind(L" - "), b = t.rfind(L" | ");
        size_t k = a == std::wstring::npos ? b : b == std::wstring::npos ? a : std::max(a, b);
        if (k == std::wstring::npos) break;
        std::wstring cola = t.substr(k + 3);
        bool quitar = cola.rfind(L"Personal", 0) == 0 || cola.rfind(L"Perfil", 0) == 0 || cola.rfind(L"Trabajo", 0) == 0;
        for (auto p : productos) if (cola.find(p) != std::wstring::npos) quitar = true;
        if (!quitar) break;
        t = t.substr(0, k);
    }
    try { t = std::regex_replace(t, std::wregex(L"\\s+(y|and) \\d+ (páginas? más|more pages?)$"), L""); } catch (...) {}
    size_t i = t.find_first_not_of(L" \t"), j = t.find_last_not_of(L" \t");
    t = i == std::wstring::npos ? std::wstring() : t.substr(i, j - i + 1);
    if (t == L"Microsoft Teams" || t == L"Nueva pestaña" || t == L"New tab") t.clear();
    return t;
}

struct BuscaVentana { const std::map<DWORD, Proc>* m; std::vector<std::wstring> nombres; DWORD raiz; HWND delante; std::wstring titulo; };

static BOOL CALLBACK alVentana(HWND h, LPARAM lp) {
    auto* b = (BuscaVentana*)lp;
    if (!IsWindowVisible(h) || GetWindow(h, GW_OWNER)) return TRUE;
    wchar_t t[512]; int n = GetWindowTextW(h, t, 512);
    if (n <= 0) return TRUE;
    DWORD pid = 0; GetWindowThreadProcessId(h, &pid);
    if (raizDe(*b->m, pid, b->nombres) != b->raiz) return TRUE;
    // la de delante si es suya; si no, la más alta (EnumWindows va de arriba abajo)
    if (b->titulo.empty() || h == b->delante) b->titulo.assign(t, n);
    return h == b->delante ? FALSE : TRUE;
}

static std::string contextoVentana(DWORD raiz, const std::vector<std::wstring>& nombres) {
    if (!raiz) return {};
    auto m = procesos();
    BuscaVentana b{&m, nombres, raiz, GetForegroundWindow(), {}};
    EnumWindows(alVentana, (LPARAM)&b);
    return u8(limpiarTitulo(b.titulo));
}

// Con «todo el sonido»: la ventana del programa que más suena ahora mismo.
static std::string contextoSistema() {
    Salida r; DWORD mejor = 0; float pmax = -90;
    if (!ejecutar(L"\"" + exeAudio() + L"\" sesiones", {}, r, 8000)) return {};
    size_t i = 0;
    while (i < r.texto.size()) {
        size_t j = r.texto.find('\n', i);
        std::string l = r.texto.substr(i, j == std::string::npos ? std::string::npos : j - i);
        i = j == std::string::npos ? r.texto.size() : j + 1;
        unsigned long pid = 0; char nom[260] = {}, est[32] = {}; float pico = -120;
        if (sscanf(l.c_str(), "pid %lu %259s %31s pico %f", &pid, nom, est, &pico) != 4 || !pid || strcmp(est, "activa")) continue;
        if (pico > pmax) { pmax = pico; mejor = (DWORD)pid; }
    }
    if (!mejor) return {};
    auto m = procesos();
    auto it = m.find(mejor);
    if (it == m.end()) return {};
    std::vector<std::wstring> n{it->second.nombre};
    return contextoVentana(raizDe(m, mejor, n), n);
}

static std::string finDelLogAudio() {
    FILE* f = _wfopen((g_dir + L"\\transcripcion.log").c_str(), L"rb");
    if (!f) return {};
    std::string t; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0) { t.append(b, n); if (t.size() > 65536) t.erase(0, t.size() - 4096); }
    fclose(f);
    t = recortar(t);
    size_t k = t.find_last_of('\n');
    return recortar(k == std::string::npos ? t : t.substr(k + 1)).substr(0, 200);
}

// Arranca enviar_audio.exe para el origen pedido. La app ya tiene abierto su socket (si no, adb cierra la conexión
// y enviar_audio termina enseguida: eso se ve aquí y se contesta que no).
static bool esCarpetaYa(const std::wstring& r) { DWORD a = GetFileAttributesW(r.c_str()); return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY); }

static bool empezarAudio(const std::wstring& serie, const std::string& origen, std::string& texto, std::string& microUsado,
                         bool grabarYo, bool grabarTodo) {
    pararAudioYa();
    std::wstring resto, micro = L"defecto"; std::string cual;
    SesionPc ses; ses.origen = origen; ses.yo = grabarYo; ses.todo = grabarTodo;
    if (origen == "prueba") ses.contexto = "Prueba de turnos";
    // el micrófono «Yo»: el elegido desde el móvil si sigue conectado; si no, el predeterminado de Windows
    std::string g = microGuardado();
    auto micros = leerMicros();
    if (g == "ninguno" || micros.empty()) micro = L"ninguno";
    else {
        const Micro* usar = nullptr;
        for (auto& m : micros) if (m.id == g) usar = &m;
        if (usar) micro = L"id:" + ancho(usar->id);
        else for (auto& m : micros) if (m.defecto) usar = &m;
        if (usar) microUsado = usar->nombre;
    }
    if (origen == "prueba") {
        // prueba de turnos con dos wav (los pone quien prueba en prueba_conversacion.txt, aquí en el PC: el móvil no manda rutas)
        FILE* f = _wfopen((g_dir + L"\\prueba_conversacion.txt").c_str(), L"rb");
        if (!f) { texto = "No hay ninguna prueba preparada en el PC"; return false; }
        char b[2048] = {}; size_t n = fread(b, 1, sizeof b - 1, f); fclose(f);
        std::string t(b, n); size_t k = t.find('\n');
        std::string a = recortar(t.substr(0, k)), y = k == std::string::npos ? "" : recortar(t.substr(k + 1));
        if (a.empty() || y.empty() || a.find('"') != std::string::npos || y.find('"') != std::string::npos) { texto = "La prueba del PC no es válida"; return false; }
        resto = L"\"fichero:" + ancho(a) + L"\""; micro = L"\"fichero:" + ancho(y) + L"\""; cual = "la prueba de turnos"; microUsado = "prueba";
    } else if (origen == "sistema") { resto = L"sistema"; cual = "todo el sonido"; ses.contexto = contextoSistema(); }
    else {
        std::vector<std::wstring> nombres = origen == "teams" ? std::vector<std::wstring>{L"ms-teams.exe"}
            : std::vector<std::wstring>{L"msedge.exe", L"chrome.exe", L"opera.exe", L"firefox.exe", L"brave.exe"};
        std::wstring exe;
        DWORD pid = elegirProceso(nombres, exe);
        if (!pid) { texto = origen == "teams" ? "Teams no está abierto en el portátil" : "No hay ningún navegador abierto en el portátil"; return false; }
        resto = L"proceso:" + std::to_wstring(pid);
        cual = nombreBonito(exe);
        ses.contexto = contextoVentana(pid, nombres);
    }
    // evento para pedirle que pare (cierra bien sus ficheros)
    std::wstring nombreEvento = L"Local\\Note10Mando_Parar_" + std::to_wstring(GetCurrentProcessId()) + L"_" + std::to_wstring(GetTickCount64());
    HANDLE evParar = CreateEventW(nullptr, TRUE, FALSE, nombreEvento.c_str());
    if (!evParar) { texto = "No pude preparar el envío del sonido"; return false; }
    std::wstring args = L"conversacion --resto " + resto + L" --micro " + micro + L" --segundos 14400 --evento-parar " + nombreEvento;
    // grabación en el portátil (sigue aunque se caiga el móvil; límite: las mismas 4 horas)
    if (grabarYo || grabarTodo) {
        SYSTEMTIME t; GetLocalTime(&t);
        wchar_t ts[32]; swprintf(ts, 32, L"%04d%02d%02d-%02d%02d%02d", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond);
        ses.dir = dirBase() + L"\\grabaciones\\" + ts;
        for (int n = 2; esCarpetaYa(ses.dir); n++) ses.dir = dirBase() + L"\\grabaciones\\" + ts + L"-" + std::to_wstring(n);
        SHCreateDirectoryExW(nullptr, ses.dir.c_str(), nullptr);
        // el contexto, al lado del audio: si el puente se reinicia antes de que llegue la transcripción, no se pierde
        if (!ses.contexto.empty()) escribirFichero(ses.dir + L"\\contexto.txt", ses.contexto);
        if (grabarYo) args += L" --grabar-yo \"" + ses.dir + L"\\yo.wav\"";
        if (grabarTodo) args += L" --grabar-todo \"" + ses.dir + L"\\todo.wav\"";
    }
    Salida r;
    if (!adb(L"-s " + serie + L" forward tcp:" + std::to_wstring(PUERTO_AUDIO) + L" " + SOCKET_AUDIO, r) || r.codigo != 0) {
        log("adb forward del audio falló: " + recortar(r.texto).substr(0, 200));
        texto = "No pude abrir el túnel del audio"; CloseHandle(evParar); return false;
    }
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE f = CreateFileW((g_dir + L"\\transcripcion.log").c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) { texto = "No pude crear transcripcion.log"; CloseHandle(evParar); return false; }
    // solo hereda el fichero del registro (ni sockets ni tubos del puente)
    SIZE_T tam = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &tam);
    std::vector<uint8_t> mem(tam);
    auto lista = (LPPROC_THREAD_ATTRIBUTE_LIST)mem.data();
    InitializeProcThreadAttributeList(lista, 1, 0, &tam);
    UpdateProcThreadAttribute(lista, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, &f, sizeof f, nullptr, nullptr);
    STARTUPINFOEXW si{}; si.StartupInfo.cb = sizeof si; si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    si.StartupInfo.hStdOutput = f; si.StartupInfo.hStdError = f;
    si.lpAttributeList = lista;
    std::wstring cmd = L"\"" + exeAudio() + L"\" " + std::to_wstring(PUERTO_AUDIO) + L" " + args;
    PROCESS_INFORMATION pi{};
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW | CREATE_SUSPENDED | EXTENDED_STARTUPINFO_PRESENT,
                             nullptr, nullptr, &si.StartupInfo, &pi);
    DeleteProcThreadAttributeList(lista);
    CloseHandle(f);
    if (!ok) { log("No pude arrancar enviar_audio.exe (" + std::to_string(GetLastError()) + ")"); texto = "No pude arrancar el envío del sonido"; CloseHandle(evParar); return false; }
    if (g_trabajo) AssignProcessToJobObject(g_trabajo, pi.hProcess);
    ResumeThread(pi.hThread); CloseHandle(pi.hThread);
    if (WaitForSingleObject(pi.hProcess, 1500) == WAIT_OBJECT_0) {
        DWORD cod = 0; GetExitCodeProcess(pi.hProcess, &cod); CloseHandle(pi.hProcess);
        log("enviar_audio terminó enseguida (código " + std::to_string(cod) + "): " + finDelLogAudio());
        texto = "El sonido no llegó al móvil"; CloseHandle(evParar); return false;
    }
    {
        std::lock_guard<std::mutex> g(g_audioMx);
        g_audioProc = pi.hProcess; g_audioParar = evParar; g_audioOrigen = origen; g_audioGraba = grabarYo || grabarTodo;
    }
    GetSystemTimeAsFileTime(&ses.inicio);
    { std::lock_guard<std::mutex> g(g_sesionMx); g_sesion = ses; }
    // si el micrófono no se pudo abrir, enviar_audio sigue sin él (lo dice en su registro)
    {
        FILE* fl = _wfopen((g_dir + L"\\transcripcion.log").c_str(), L"rb");
        std::string t; char b[4096]; size_t n;
        if (fl) { while ((n = fread(b, 1, sizeof b, fl)) > 0 && t.size() < 65536) t.append(b, n); fclose(fl); }
        if (t.find("AVISO: no puedo abrir el micrófono") != std::string::npos) microUsado.clear();
    }
    std::string conMicro = microUsado.empty() ? ", sin tu micrófono" : origen == "prueba" ? "" : " y tu micrófono";
    log("Transcripción: el portátil manda " + (origen == "sistema" ? cual : "el sonido de " + cual) +
        (microUsado.empty() ? " (sin micrófono)" : "; «Yo» = " + microUsado) + ".");
    texto = (origen == "sistema" ? "El portátil manda todo su sonido" : "El portátil manda el sonido de " + cual) + conMicro;
    if (grabarYo || grabarTodo) {
        texto += grabarYo && grabarTodo ? "; graba tu voz y la conversación" : grabarYo ? "; graba tu voz" : "; graba la conversación";
        log(std::string("Grabando en el portátil: ") + (grabarYo && grabarTodo ? "mi voz y la conversación" : grabarYo ? "mi voz" : "la conversación") + ".");
    }
    return true;
}

// ------------------------------------------------------------------ guardar la transcripción en el PC (1.2.0)
// El móvil manda «transcripcion <idioma> <aaaammddhhmmss> <segundos> <auto|preguntar>», un salto de línea y el
// texto (.md). El puente pone el nombre (idioma, fecha, hora, duración y contexto) y lo junta con el audio grabado
// de esa sesión. «auto»: a la carpeta de transcripciones sin preguntar. «preguntar»: queda pendiente (en disco, en
// %LOCALAPPDATA%\Note10Mando\pendientes) y salta un aviso; al pulsarlo se abre «Guardar como».
static std::atomic<HWND> g_ventana{nullptr};
static std::atomic<bool> g_carpetaCambiada{false};
static std::atomic<bool> g_movilConectado{false};
static const UINT WM_ICONO = WM_APP + 1, WM_AVISO = WM_APP + 2, WM_PEDIR_CARPETA = WM_APP + 3;
enum { ACC_NADA, ACC_ABRIR, ACC_GUARDAR, ACC_CARPETA };
static std::mutex g_avisoMx;
static std::wstring g_avisoTitulo, g_avisoTexto, g_avisoRuta;
static int g_avisoAccion = ACC_NADA;

static void avisar(const std::wstring& titulo, const std::wstring& texto, int accion, const std::wstring& ruta) {
    { std::lock_guard<std::mutex> g(g_avisoMx); g_avisoTitulo = titulo; g_avisoTexto = texto; g_avisoAccion = accion; g_avisoRuta = ruta; }
    if (HWND h = g_ventana.load()) PostMessageW(h, WM_AVISO, 0, 0);
}

static std::wstring leerTextoW(const std::wstring& ruta, size_t max = 4096) {
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (!f) return {};
    std::string t; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0 && t.size() < max) t.append(b, n);
    fclose(f);
    return ancho(recortar(t));
}
static bool escribirFichero(const std::wstring& ruta, const std::string& datos) {
    FILE* f = _wfopen(ruta.c_str(), L"wb");
    if (!f) return false;
    bool ok = fwrite(datos.data(), 1, datos.size(), f) == datos.size();
    return fclose(f) == 0 && ok;
}
static bool esCarpeta(const std::wstring& r) { DWORD a = GetFileAttributesW(r.c_str()); return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY); }

// ------------------------------------------------------------------ fondo de la webcam y 4K (desde la 1.7.0, 9-12-2026)
// «Ninguno» (lo de siempre): la webcam la lleva el asistente, con scrcpy. «Desenfocar»: el puente arranca
// webcam_fondo.py con el Python del asistente; le pide la webcam al asistente, tiene su propia sesión de la cámara
// nativa y, cuando una aplicación de Windows la abre, la saca de la app del móvil con el fondo desenfocado (todo el
// cálculo en el móvil; el portátil solo decodifica en su gráfica). Lo elegido se guarda en fondo.txt y vuelve al
// arrancar el puente. Para pararlo, su evento «parar»: devuelve la webcam al asistente si estaba puesta. Si muere sin
// poder devolverla (se cae el puente), su estado no dirá «terminado» y el puente se la devuelve al asistente.
// Mientras hay fondo, «Usar» y «Dejar» de la app van al ayudante (sus eventos «usar» y «dejar»).
// 4K: la cámara «Note 10+» solo ofrece 3840x2160 a Windows si C:\ProgramData\Note10Cam\ajustes.txt dice 4k=1 (lo lee
// la fuente de vídeo cada vez que una aplicación abre la cámara; sin el fichero, sin 4K). Lo escribe el puente con
// «camara 4k si|no». Que la fuente instalada ya lo entienda se mira buscando el nombre de ese fichero en la DLL.
static std::mutex g_fondoMx;                   // arrancar y parar el ayudante (solo lo hace el hilo del fondo)
static std::mutex g_fondoEvMx;                 // sus eventos (también desde las órdenes del móvil)
static HANDLE g_fondoProc = nullptr;
static DWORD g_fondoPid = 0;
static HANDLE g_fondoEv[3] = {};               // parar, usar, dejar (de reinicio manual: los quita el ayudante)
static HANDLE g_fondoCambio = nullptr;         // despierta al hilo del fondo
static std::atomic<bool> g_conAyudante{false};  // 1.8.0: hay fondo o algún efecto: la webcam la sirve webcam_fondo
static std::atomic<bool> g_fondoFallo{false};  // se paró solo varias veces seguidas: no se insiste hasta otra orden
static const wchar_t* AJUSTES_CAMARA = L"C:\\ProgramData\\Note10Cam\\ajustes.txt";

static std::wstring rutaFondo() { return g_dir + L"\\fondo.txt"; }
static std::wstring rutaEstadoFondo() { return g_dir + L"\\webcam_fondo_estado.json"; }
static std::wstring rutaLogFondo() { return g_dir + L"\\webcam_fondo.log"; }

static std::string leerBytes(const std::wstring& ruta, size_t max) {
    FILE* f = _wfopen(ruta.c_str(), L"rb");
    if (!f) return {};
    std::string t; char b[8192]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0 && t.size() < max) t.append(b, n);
    fclose(f);
    return t;
}

static std::string ultimaLinea(const std::wstring& ruta) {
    std::string t = leerBytes(ruta, 1u << 20);
    while (!t.empty() && (t.back() == '\n' || t.back() == '\r')) t.pop_back();
    size_t k = t.find_last_of('\n');
    return (k == std::string::npos ? t : t.substr(k + 1)).substr(0, 200);
}

// El JSON del ayudante tal cual (una línea, un objeto), o "" si no hay o no se entiende
static std::string estadoFondoJson() {
    std::string j = leerBytes(rutaEstadoFondo(), 8192);
    while (!j.empty() && (j.back() == '\n' || j.back() == '\r' || j.back() == ' ')) j.pop_back();
    if (j.size() < 2 || j.front() != '{' || j.back() != '}' || j.find('\n') != std::string::npos) return {};
    return j;
}

static std::string estadoDe(const std::string& j) {
    size_t i = j.find("\"estado\": \"");
    if (i == std::string::npos) return {};
    i += 11;
    size_t k = j.find('"', i);
    return k == std::string::npos ? std::string() : j.substr(i, k - i);
}

// 1.8.0: lo elegido para la webcam. fondo.txt: la primera línea es el fondo (ninguno|desenfocar|reflex; la 1.7.0 solo
// mira si empieza por «desenfocar») y debajo, una por línea, los efectos: encuadre=0|1, luz=0..100, cara=0|1,
// ruido=0|1. webcam_fondo.py lee el mismo fichero y rehace la conexión con el móvil cuando cambia.
struct EfectosWebcam { std::string fondo = "ninguno"; bool encuadre = false; int luz = 0; bool cara = false; bool ruido = false; };
static std::mutex g_efMx;
static EfectosWebcam g_ef;
static bool necesitaAyudante(const EfectosWebcam& e) { return e.fondo != "ninguno" || e.encuadre || e.luz > 0 || e.cara || e.ruido; }
static EfectosWebcam efectosAhora() { std::lock_guard<std::mutex> g(g_efMx); return g_ef; }

static EfectosWebcam leerEfectos() {
    EfectosWebcam e;
    std::string t = leerBytes(rutaFondo(), 4096);
    size_t i = 0;
    for (int n = 0; i <= t.size(); n++) {
        size_t k = t.find('\n', i);
        std::string l = t.substr(i, k == std::string::npos ? std::string::npos : k - i);
        while (!l.empty() && (l.back() == '\r' || l.back() == ' ')) l.pop_back();
        if (n == 0) { if (l == "desenfocar" || l == "reflex") e.fondo = l; }
        else if (l == "encuadre=1") e.encuadre = true;
        else if (l == "cara=1") e.cara = true;
        else if (l == "ruido=1") e.ruido = true;
        else if (l.rfind("luz=", 0) == 0) e.luz = std::max(0, std::min(100, atoi(l.c_str() + 4)));
        if (k == std::string::npos) break;
        i = k + 1;
    }
    return e;
}

static std::string textoEfectos(const EfectosWebcam& e) {
    return e.fondo + "\r\nencuadre=" + (e.encuadre ? "1" : "0") + "\r\nluz=" + std::to_string(e.luz) +
           "\r\ncara=" + (e.cara ? "1" : "0") + "\r\nruido=" + (e.ruido ? "1" : "0") + "\r\n";
}

// Si el ayudante murió sin devolver la webcam (su estado no es «terminado» ni «apagada»), se la devuelve al
// asistente: así nunca se queda sin webcam sin saberlo.
static void devolverWebcamSiHaceFalta() {
    std::string e = estadoDe(estadoFondoJson());
    if (e.empty() || e == "terminado" || e == "apagada") return;
    std::string r;
    int cod = pedirAsistente(true, "{\"accion\":\"usar\"}", r, 30000);
    log("El fondo no terminó bien (estado «" + e + "»): " +
        (cod == 200 ? std::string("webcam devuelta al asistente.") : std::string("no pude devolver la webcam al asistente; pulsa «Usar».")));
    escribirFichero(rutaEstadoFondo(), "{\"estado\": \"terminado\"}");
}

// El ayudante corre con el lanzador del entorno de Python, que arranca el intérprete como hijo: para pararlo a la
// fuerza hay que parar el árbol entero.
static void matarArbol(DWORD pid, int nivel = 0) {
    if (nivel > 4) return;
    std::vector<DWORD> hijos;
    HANDLE s = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (s != INVALID_HANDLE_VALUE) {
        PROCESSENTRY32W e{}; e.dwSize = sizeof e;
        for (BOOL ok = Process32FirstW(s, &e); ok; ok = Process32NextW(s, &e))
            if (e.th32ParentProcessID == pid && e.th32ProcessID != pid) hijos.push_back(e.th32ProcessID);
        CloseHandle(s);
    }
    for (DWORD h : hijos) matarArbol(h, nivel + 1);
    if (HANDLE p = OpenProcess(PROCESS_TERMINATE, FALSE, pid)) { TerminateProcess(p, 1); CloseHandle(p); }
}

// con g_fondoMx cogido
static void cerrarFondo() {
    if (g_fondoProc) { CloseHandle(g_fondoProc); g_fondoProc = nullptr; g_fondoPid = 0; }
    std::lock_guard<std::mutex> g(g_fondoEvMx);
    for (auto& h : g_fondoEv) if (h) { CloseHandle(h); h = nullptr; }
}

// 1.8.2: el Python de los ayudantes (webcam_fondo.py y retorno.py): el que va dentro del paquete (python\) o, si no
// lo hay (este portátil), el del asistente. Vacío si no hay ninguno.
static std::wstring rutaPython() {
    for (const wchar_t* rel : {L"\\..\\..\\python\\python.exe", L"\\..\\..\\webcam\\.venv\\Scripts\\python.exe"}) {
        wchar_t c[MAX_PATH];
        GetFullPathNameW((g_dir + rel).c_str(), MAX_PATH, c, nullptr);
        if (GetFileAttributesW(c) != INVALID_FILE_ATTRIBUTES) return c;
    }
    return {};
}

// con g_fondoMx cogido
static bool arrancarFondo(std::string& texto) {
    std::wstring py = rutaPython(), script = g_dir + L"\\webcam_fondo.py";
    if (py.empty()) py = L"python.exe";   // no existe: lo dice la línea siguiente
    if (GetFileAttributesW(py.c_str()) == INVALID_FILE_ATTRIBUTES) { texto = "No encuentro el Python del asistente"; return false; }
    if (GetFileAttributesW(script.c_str()) == INVALID_FILE_ATTRIBUTES) { texto = "No encuentro webcam_fondo.py"; return false; }
    std::wstring base = L"Local\\Note10Fondo_" + std::to_wstring(GetCurrentProcessId()) + L"_" + std::to_wstring(GetTickCount64());
    HANDLE ev[3] = {};
    const wchar_t* nombres[3] = {L"_parar", L"_usar", L"_dejar"};
    for (int i = 0; i < 3; i++) {
        ev[i] = CreateEventW(nullptr, TRUE, FALSE, (base + nombres[i]).c_str());
        if (!ev[i]) { for (int k = 0; k < i; k++) CloseHandle(ev[k]); texto = "No pude preparar los eventos del fondo"; return false; }
    }
    DeleteFileW(rutaEstadoFondo().c_str());
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE f = CreateFileW(rutaLogFondo().c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) { for (auto h : ev) CloseHandle(h); texto = "No pude crear webcam_fondo.log"; return false; }
    // solo hereda el fichero del registro (ni sockets ni tubos del puente)
    SIZE_T tam = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &tam);
    std::vector<uint8_t> mem(tam);
    auto lista = (LPPROC_THREAD_ATTRIBUTE_LIST)mem.data();
    InitializeProcThreadAttributeList(lista, 1, 0, &tam);
    UpdateProcThreadAttribute(lista, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, &f, sizeof f, nullptr, nullptr);
    STARTUPINFOEXW si{}; si.StartupInfo.cb = sizeof si; si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    si.StartupInfo.hStdOutput = f; si.StartupInfo.hStdError = f;
    si.lpAttributeList = lista;
    std::wstring cmd = L"\"" + py + L"\" \"" + script + L"\" --evento " + base + L" --estado \"" + rutaEstadoFondo() + L"\"";
    PROCESS_INFORMATION pi{};
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW | CREATE_SUSPENDED | EXTENDED_STARTUPINFO_PRESENT,
                             nullptr, g_dir.c_str(), &si.StartupInfo, &pi);
    DeleteProcThreadAttributeList(lista);
    CloseHandle(f);
    if (!ok) { for (auto h : ev) CloseHandle(h); texto = "No pude arrancar webcam_fondo.py (" + std::to_string(GetLastError()) + ")"; return false; }
    if (g_trabajo) AssignProcessToJobObject(g_trabajo, pi.hProcess);   // si el puente muere, el ayudante también
    ResumeThread(pi.hThread); CloseHandle(pi.hThread);
    g_fondoProc = pi.hProcess; g_fondoPid = pi.dwProcessId;
    { std::lock_guard<std::mutex> g(g_fondoEvMx); for (int i = 0; i < 3; i++) g_fondoEv[i] = ev[i]; }
    log("Fondo desenfocado: webcam_fondo.py arrancado (pid " + std::to_string(pi.dwProcessId) + ").");
    return true;
}

// con g_fondoMx cogido: la orden de parar (devuelve la webcam al asistente) y, si en msMax no ha terminado, a la fuerza
static void pararFondo(DWORD msMax) {
    if (!g_fondoProc) return;
    { std::lock_guard<std::mutex> g(g_fondoEvMx); if (g_fondoEv[0]) SetEvent(g_fondoEv[0]); }
    if (WaitForSingleObject(g_fondoProc, msMax) == WAIT_TIMEOUT) {
        matarArbol(g_fondoPid);
        WaitForSingleObject(g_fondoProc, 3000);
        log("webcam_fondo no paró con la orden: lo he parado a la fuerza.");
    }
    cerrarFondo();
    log("Fondo desenfocado parado: " + ultimaLinea(rutaLogFondo()));
    devolverWebcamSiHaceFalta();
}

// Una orden de «Usar» (1) o «Dejar» (2) para el ayudante
static bool senalFondo(int i) {
    std::lock_guard<std::mutex> g(g_fondoEvMx);
    return g_fondoEv[i] && SetEvent(g_fondoEv[i]);
}

// 1.8.0: guarda lo elegido (de una vez: el ayudante lee el fichero mientras corre) y despierta al hilo del fondo
static void aplicarEfectos(const EfectosWebcam& e, const char* quien) {
    { std::lock_guard<std::mutex> g(g_efMx); g_ef = e; }
    g_conAyudante = necesitaAyudante(e);
    g_fondoFallo = false;
    std::wstring tmp = rutaFondo() + L".tmp";
    if (!escribirFichero(tmp, textoEfectos(e)) || !MoveFileExW(tmp.c_str(), rutaFondo().c_str(), MOVEFILE_REPLACE_EXISTING))
        escribirFichero(rutaFondo(), textoEfectos(e));
    auto sn = [](bool b) { return b ? "sí" : "no"; };
    log("Webcam: fondo " + e.fondo + ", encuadre " + sn(e.encuadre) + ", luz " + std::to_string(e.luz) + ", exposición por la cara " +
        sn(e.cara) + ", menos ruido " + sn(e.ruido) + "; desde " + quien + ".");
    if (g_fondoCambio) SetEvent(g_fondoCambio);
}

// Lleva el ayudante a lo elegido: lo arranca, lo para o lo vuelve a arrancar si se paró solo (como mucho 3 veces en
// 2 minutos). Al parar el puente, lo para con su orden (y la webcam vuelve al asistente).
static void hiloFondo() {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (!g_conAyudante) { std::lock_guard<std::mutex> g(g_fondoMx); devolverWebcamSiHaceFalta(); }
    std::vector<ULONGLONG> muertes;
    ULONGLONG esperarHasta = 0;
    while (!g_parar) {
        WaitForSingleObject(g_fondoCambio, 1000);
        if (g_parar) break;
        std::lock_guard<std::mutex> g(g_fondoMx);
        if (g_fondoProc && WaitForSingleObject(g_fondoProc, 0) == WAIT_OBJECT_0) {
            DWORD cod = 0; GetExitCodeProcess(g_fondoProc, &cod);
            cerrarFondo();
            log("webcam_fondo terminó solo (código " + std::to_string(cod) + "): " + ultimaLinea(rutaLogFondo()));
            devolverWebcamSiHaceFalta();
            ULONGLONG ahora = GetTickCount64();
            muertes.push_back(ahora);
            muertes.erase(std::remove_if(muertes.begin(), muertes.end(), [ahora](ULONGLONG t) { return ahora - t > 120000; }), muertes.end());
            if (muertes.size() >= 3 && g_conAyudante) {
                g_fondoFallo = true; muertes.clear();
                log("El fondo se ha parado solo 3 veces en 2 minutos: no lo vuelvo a arrancar hasta otra orden.");
            }
            esperarHasta = ahora + 5000;
        }
        if (g_conAyudante && !g_fondoProc && !g_fondoFallo && GetTickCount64() >= esperarHasta) {
            std::string t;
            if (!arrancarFondo(t)) { log("Fondo desenfocado: " + t); g_fondoFallo = true; }
        } else if (!g_conAyudante && g_fondoProc) {
            pararFondo(45000);
        }
    }
    {
        std::lock_guard<std::mutex> g(g_fondoMx);
        if (g_fondoProc) pararFondo(45000);
    }
    CoUninitialize();
}

static bool leer4k() { return leerBytes(AJUSTES_CAMARA, 4096).find("4k=1") != std::string::npos; }
static bool poner4k(bool si) { return escribirFichero(AJUSTES_CAMARA, si ? "4k=1\r\n" : "4k=0\r\n"); }

// ¿La fuente de vídeo instalada ya lee ajustes.txt? (la de antes del 9-12 ofrece siempre el 4K)
static bool dllCon4k() {
    static std::mutex mx;
    static FILETIME visto{};
    static bool resultado = false;
    std::wstring dll = carpetaConocida(FOLDERID_ProgramFiles) + L"\\Note10Cam\\Note10CamFuente.dll";
    WIN32_FILE_ATTRIBUTE_DATA a{};
    if (!GetFileAttributesExW(dll.c_str(), GetFileExInfoStandard, &a)) return false;
    std::lock_guard<std::mutex> g(mx);
    if (CompareFileTime(&a.ftLastWriteTime, &visto) == 0) return resultado;
    std::string b = leerBytes(dll, 8u << 20);
    static const wchar_t marca[] = L"Note10Cam\\ajustes.txt";
    std::string m((const char*)marca, sizeof marca - sizeof(wchar_t));
    resultado = b.find(m) != std::string::npos;
    visto = a.ftLastWriteTime;
    return resultado;
}

static std::string mensajeCamara() {
    std::string r;
    if (pedirAsistente(false, "", r, 3000) != 200 || r.empty() || r[0] != '{') return "{\"t\":\"camara\",\"datos\":null}";
    size_t fin = r.find_last_of('}');
    if (fin == std::string::npos) return "{\"t\":\"camara\",\"datos\":null}";
    // lo de la 1.7.0 y la 1.8.0, dentro de «datos» (los mandos de la sección Cámara leen ahí todo)
    bool d = g_conAyudante;
    EfectosWebcam ef = efectosAhora();
    auto tf = [](bool b) { return b ? "true" : "false"; };
    std::string extra = ",\"fondo\":\"" + ef.fondo + "\",\"ayudante\":" + tf(d) + ",\"efectos\":{\"encuadre\":" + tf(ef.encuadre) +
                        ",\"luz\":" + std::to_string(ef.luz) + ",\"cara\":" + tf(ef.cara) + ",\"ruido\":" + tf(ef.ruido) + "}";
    if (d) {
        std::string e;
        bool corre;
        { std::lock_guard<std::mutex> g(g_fondoEvMx); corre = g_fondoEv[0] != nullptr; }
        if (g_fondoFallo) e = "{\"estado\":\"error\",\"detalle\":\"La webcam con efectos falló: mira webcam_fondo.log en el PC\"}";
        else if (corre) e = estadoFondoJson();
        if (e.empty() || estadoDe(e) == "terminado") e = "{\"estado\":\"arrancando\",\"detalle\":\"\"}";
        extra += ",\"webcam_fondo\":" + e;
    }
    extra += std::string(",\"k4\":{\"instalado\":") + (dllCon4k() ? "true" : "false") + ",\"activo\":" + (leer4k() ? "true" : "false") + "}";
    return "{\"t\":\"camara\",\"datos\":" + r.substr(0, fin) + extra + "}}";
}

// ------------------------------------------------------------------ EN DIRECTO, chuleta y retorno (1.8.0, 9-12-2026)
// EN DIRECTO: cada 2 s se mira si una aplicación de Windows tiene abierta la webcam «Note 10+» (el estado «en_uso» del
// que la lleve: webcam_fondo o el asistente) y el icono de la bandeja se pone rojo mientras tanto.
static std::atomic<bool> g_enDirecto{false};

// El estado de la webcam según el asistente (apagada, lista, en_uso...); vacío si no contesta.
static std::string estadoWebcamAsistente() {
    std::string r;
    if (pedirAsistente(false, "", r, 3000) != 200) return {};
    size_t i = r.find("\"webcam\"");
    if (i == std::string::npos) return {};
    i = r.find("\"estado\"", i);
    if (i == std::string::npos) return {};
    i = r.find(':', i);
    if (i == std::string::npos) return {};
    i = r.find('"', i);
    if (i == std::string::npos) return {};
    size_t k = r.find('"', i + 1);
    return k == std::string::npos ? std::string() : r.substr(i + 1, k - i - 1);
}

static bool webcamEnUsoAhora() {
    if (g_conAyudante) return estadoDe(estadoFondoJson()) == "en_uso";
    return estadoWebcamAsistente() == "en_uso";
}

// 1.8.1: el cambio del 4K espera aquí hasta que ninguna aplicación use la webcam; entonces se quita la cámara de
// Windows y se vuelve a poner, para que la fuente se cree de nuevo y lea ajustes.txt.
static std::atomic<bool> g_4kPendiente{false};

static void recrearCamara() {
    if (g_conAyudante) {
        // con fondo o efectos, la cámara la lleva webcam_fondo: «dejar» y «usar» le hacen quitarla y ponerla
        if (!senalFondo(2)) { log("4K: el ayudante del fondo no está; valdrá cuando vuelva a crear la cámara."); return; }
        Sleep(1500);
        senalFondo(1);
        log("4K: cámara quitada y puesta otra vez (con fondo) para que Windows vea el cambio.");
        return;
    }
    std::string est = estadoWebcamAsistente(), r;
    if (est.empty() || est == "apagada") {
        log("4K: la webcam no está puesta en Windows; el cambio vale la próxima vez que se ponga.");
        return;
    }
    pedirAsistente(true, "{\"accion\":\"dejar\"}", r, 10000);
    for (int i = 0; i < 40 && estadoWebcamAsistente() != "apagada"; i++) Sleep(500);
    int cod = pedirAsistente(true, "{\"accion\":\"usar\"}", r, 30000);
    bool ok = cod == 200 && r.find("\"ok\"") != std::string::npos;
    log(ok ? "4K: cámara quitada y puesta otra vez para que Windows vea el cambio."
           : "4K: OJO, el asistente no volvió a poner la webcam: pulsa «Usar» en la app.");
}

static void hiloDirecto() {
    CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    bool antes = false;
    while (WaitForSingleObject(g_eventoParar, 2000) == WAIT_TIMEOUT && !g_parar) {
        bool d = webcamEnUsoAhora();
        if (d != antes) log(d ? "EN DIRECTO: una aplicación está usando la webcam." : "La webcam ya no está en directo.");
        antes = d;
        g_enDirecto = d;
        if (!d && g_4kPendiente.exchange(false)) recrearCamara();
    }
    g_enDirecto = false;
    CoUninitialize();
}

// La chuleta de las llamadas: un texto que el usuario escribe en el PC y la app enseña junto a la lente («Modo llamada»).
static std::wstring rutaChuleta() {
    wchar_t c[MAX_PATH];
    GetFullPathNameW((g_dir + L"\\..\\..\\chuleta.txt").c_str(), MAX_PATH, c, nullptr);
    return c;
}

static std::string mensajeChuleta() {
    std::string t = leerBytes(rutaChuleta(), 16384);
    if (t.size() >= 3 && (uint8_t)t[0] == 0xEF && (uint8_t)t[1] == 0xBB && (uint8_t)t[2] == 0xBF) t.erase(0, 3);
    if (t.size() > 8000) {   // corta en un salto de línea (sin partir letras)
        size_t k = t.rfind('\n', 8000);
        t.resize(k == std::string::npos ? 0 : k);
    }
    return "{\"t\":\"chuleta\",\"texto\":" + jsonTexto(t) + "}";
}

static bool abrirChuleta() {
    std::wstring r = rutaChuleta();
    if (GetFileAttributesW(r.c_str()) == INVALID_FILE_ATTRIBUTES)
        escribirFichero(r, "\xEF\xBB\xBF" "Chuleta para las llamadas: escribe aquí lo que quieras tener a mano.\r\n"
                           "La app la enseña junto a la lente en «Modo llamada» y se actualiza al guardar.\r\n");
    std::wstring arg = L"\"" + r + L"\"";
    return (INT_PTR)ShellExecuteW(nullptr, L"open", L"notepad.exe", arg.c_str(), nullptr, SW_SHOWNORMAL) > 32;
}

// Retorno: retorno.py (con el Python del asistente) busca la ventana de la llamada de Teams, la copia en pequeño, la
// codifica en H.264 con la gráfica y la manda a la app por adb (su socket «note10mando_retorno»). Solo uno a la vez;
// para con «retorno parar», al caerse el enlace con el móvil o al parar el puente (y muere con él: job object).
static std::mutex g_retMx;
static HANDLE g_retProc = nullptr;
static DWORD g_retPid = 0;
static HANDLE g_retEv[2] = {};   // parar, siguiente (de reinicio manual: los quita retorno.py)

static std::wstring rutaLogRetorno() { return g_dir + L"\\retorno.log"; }

// con g_retMx cogido
static void cerrarRetorno() {
    if (g_retProc) { CloseHandle(g_retProc); g_retProc = nullptr; g_retPid = 0; }
    for (auto& h : g_retEv) if (h) { CloseHandle(h); h = nullptr; }
}

static bool arrancarRetorno(const std::wstring& serie, std::string& texto) {
    std::lock_guard<std::mutex> g(g_retMx);
    if (g_retProc && WaitForSingleObject(g_retProc, 0) == WAIT_TIMEOUT) return true;   // ya va
    cerrarRetorno();
    for (wchar_t ch : serie)
        if (!iswalnum(ch) && ch != L'.' && ch != L':' && ch != L'-' && ch != L'_') { texto = "Serie del móvil rara: no arranco el retorno"; return false; }
    std::wstring py = rutaPython(), script = g_dir + L"\\retorno.py";
    if (py.empty()) py = L"python.exe";   // no existe: lo dice la línea siguiente
    if (GetFileAttributesW(py.c_str()) == INVALID_FILE_ATTRIBUTES) { texto = "No encuentro el Python del asistente"; return false; }
    if (GetFileAttributesW(script.c_str()) == INVALID_FILE_ATTRIBUTES) { texto = "No encuentro retorno.py"; return false; }
    std::wstring base = L"Local\\Note10Retorno_" + std::to_wstring(GetCurrentProcessId()) + L"_" + std::to_wstring(GetTickCount64());
    HANDLE ev[2] = {};
    const wchar_t* nombres[2] = {L"_parar", L"_siguiente"};
    for (int i = 0; i < 2; i++) {
        ev[i] = CreateEventW(nullptr, TRUE, FALSE, (base + nombres[i]).c_str());
        if (!ev[i]) { for (int k = 0; k < i; k++) CloseHandle(ev[k]); texto = "No pude preparar los eventos del retorno"; return false; }
    }
    SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
    HANDLE f = CreateFileW(rutaLogRetorno().c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (f == INVALID_HANDLE_VALUE) { for (auto h : ev) CloseHandle(h); texto = "No pude crear retorno.log"; return false; }
    SIZE_T tam = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &tam);
    std::vector<uint8_t> mem(tam);
    auto lista = (LPPROC_THREAD_ATTRIBUTE_LIST)mem.data();
    InitializeProcThreadAttributeList(lista, 1, 0, &tam);
    UpdateProcThreadAttribute(lista, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, &f, sizeof f, nullptr, nullptr);
    STARTUPINFOEXW si{}; si.StartupInfo.cb = sizeof si; si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    si.StartupInfo.hStdOutput = f; si.StartupInfo.hStdError = f;
    si.lpAttributeList = lista;
    std::wstring cmd = L"\"" + py + L"\" \"" + script + L"\" --serie " + serie + L" --evento " + base;
    PROCESS_INFORMATION pi{};
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW | CREATE_SUSPENDED | EXTENDED_STARTUPINFO_PRESENT,
                             nullptr, g_dir.c_str(), &si.StartupInfo, &pi);
    DeleteProcThreadAttributeList(lista);
    CloseHandle(f);
    if (!ok) { for (auto h : ev) CloseHandle(h); texto = "No pude arrancar retorno.py (" + std::to_string(GetLastError()) + ")"; return false; }
    if (g_trabajo) AssignProcessToJobObject(g_trabajo, pi.hProcess);
    ResumeThread(pi.hThread); CloseHandle(pi.hThread);
    g_retProc = pi.hProcess; g_retPid = pi.dwProcessId;
    g_retEv[0] = ev[0]; g_retEv[1] = ev[1];
    log("Retorno de la llamada: retorno.py arrancado (pid " + std::to_string(pi.dwProcessId) + ").");
    return true;
}

static void pararRetorno(DWORD msMax = 5000) {
    std::lock_guard<std::mutex> g(g_retMx);
    if (!g_retProc) return;
    if (g_retEv[0]) SetEvent(g_retEv[0]);
    if (WaitForSingleObject(g_retProc, msMax) == WAIT_TIMEOUT) {
        matarArbol(g_retPid);
        WaitForSingleObject(g_retProc, 2000);
    }
    cerrarRetorno();
    log("Retorno de la llamada parado: " + ultimaLinea(rutaLogRetorno()));
}

static bool siguienteRetorno() {
    std::lock_guard<std::mutex> g(g_retMx);
    return g_retProc && g_retEv[1] && SetEvent(g_retEv[1]);
}

// Carpeta de las transcripciones: la elegida (carpeta.txt) o %USERPROFILE%\Transcripciones: la carpeta del usuario,
// que no se sincroniza con la nube (Documentos y Escritorio sí pueden, y ahí se subirían voces de otros).
static std::wstring carpetaDestino() {
    std::wstring c = leerTextoW(g_dir + L"\\carpeta.txt");
    if (c.empty() || !esCarpeta(c)) c = carpetaConocida(FOLDERID_Profile) + L"\\Transcripciones";
    SHCreateDirectoryExW(nullptr, c.c_str(), nullptr);
    return c;
}

static std::wstring limpiarNombre(const std::wstring& s) {
    std::wstring r;
    for (wchar_t c : s) {
        if (c < 32 || wcschr(L"<>:\"/\\|?*", c)) c = L' ';
        if (c == L' ' && (r.empty() || r.back() == L' ')) continue;
        r += c;
    }
    if (r.size() > 120) r.resize(120);
    while (!r.empty() && (r.back() == L' ' || r.back() == L'.')) r.pop_back();
    return r;
}

static std::wstring duracionTexto(long s) {
    wchar_t b[32];
    long min = (s + 30) / 60;
    if (s < 60) swprintf(b, 32, L"%ld s", s);
    else if (min < 60) swprintf(b, 32, L"%ld min", min);
    else swprintf(b, 32, L"%ld h %ld min", min / 60, min % 60);
    return b;
}

// Mueve la transcripción y su audio de la carpeta pendiente a dir, con el nombre base.
static bool colocar(const std::wstring& pend, const std::wstring& dir, const std::wstring& base, std::wstring& md, bool reemplazar) {
    DWORD fl = MOVEFILE_COPY_ALLOWED | (reemplazar ? MOVEFILE_REPLACE_EXISTING : 0);
    md = dir + L"\\" + base + L".md";
    if (!MoveFileExW((pend + L"\\transcripcion.md").c_str(), md.c_str(), fl)) return false;
    if (GetFileAttributesW((pend + L"\\yo.wav").c_str()) != INVALID_FILE_ATTRIBUTES)
        MoveFileExW((pend + L"\\yo.wav").c_str(), (dir + L"\\" + base + L" (mi voz).wav").c_str(), fl);
    if (GetFileAttributesW((pend + L"\\todo.wav").c_str()) != INVALID_FILE_ATTRIBUTES)
        MoveFileExW((pend + L"\\todo.wav").c_str(), (dir + L"\\" + base + L" (conversación).wav").c_str(), fl);
    DeleteFileW((pend + L"\\nombre.txt").c_str());
    RemoveDirectoryW(pend.c_str());
    return true;
}

static std::vector<std::wstring> pendientes() {     // de la más nueva a la más vieja
    std::vector<std::wstring> v;
    WIN32_FIND_DATAW d; HANDLE h = FindFirstFileW((dirBase() + L"\\pendientes\\*").c_str(), &d);
    if (h == INVALID_HANDLE_VALUE) return v;
    do {
        std::wstring n = d.cFileName;
        if ((d.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) && n != L"." && n != L".." &&
            GetFileAttributesW((dirBase() + L"\\pendientes\\" + n + L"\\transcripcion.md").c_str()) != INVALID_FILE_ATTRIBUTES)
            v.push_back(dirBase() + L"\\pendientes\\" + n);
    } while (FindNextFileW(h, &d));
    FindClose(h);
    std::sort(v.rbegin(), v.rend());
    return v;
}

// La carpeta de grabaciones (aaaammdd-hhmmss, hora local del portátil) que empezó a la vez que la sesión del móvil
// (±2 min, hora local del móvil) y tiene audio. Sirve aunque el puente se haya reiniciado o haya habido otra después.
static std::wstring buscarGrabacion(const std::string& ini) {
    auto segundos = [](int Y, int M, int D, int h, int m, int s) -> int64_t {
        SYSTEMTIME st{}; st.wYear = (WORD)Y; st.wMonth = (WORD)M; st.wDay = (WORD)D; st.wHour = (WORD)h; st.wMinute = (WORD)m; st.wSecond = (WORD)s;
        FILETIME f{}; if (!SystemTimeToFileTime(&st, &f)) return -1;
        return (((int64_t)f.dwHighDateTime << 32) | f.dwLowDateTime) / 10000000;
    };
    int64_t objetivo = segundos(atoi(ini.substr(0, 4).c_str()), atoi(ini.substr(4, 2).c_str()), atoi(ini.substr(6, 2).c_str()),
                                atoi(ini.substr(8, 2).c_str()), atoi(ini.substr(10, 2).c_str()), atoi(ini.substr(12, 2).c_str()));
    if (objetivo < 0) return {};
    std::wstring mejor, base = dirBase() + L"\\grabaciones\\"; int64_t dmin = 121;
    WIN32_FIND_DATAW d; HANDLE h = FindFirstFileW((base + L"*").c_str(), &d);
    if (h == INVALID_HANDLE_VALUE) return {};
    do {
        int Y, M, D, hh, mm, ss;
        if (!(d.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) || swscanf(d.cFileName, L"%4d%2d%2d-%2d%2d%2d", &Y, &M, &D, &hh, &mm, &ss) != 6) continue;
        int64_t t = segundos(Y, M, D, hh, mm, ss);
        std::wstring r = base + d.cFileName;
        bool audio = GetFileAttributesW((r + L"\\yo.wav").c_str()) != INVALID_FILE_ATTRIBUTES ||
                     GetFileAttributesW((r + L"\\todo.wav").c_str()) != INVALID_FILE_ATTRIBUTES;
        if (t >= 0 && audio && std::llabs(t - objetivo) < dmin) { dmin = std::llabs(t - objetivo); mejor = r; }
    } while (FindNextFileW(h, &d));
    FindClose(h);
    return mejor;
}

static bool recibirTranscripcion(const std::vector<std::string>& p, const std::string& cuerpo, std::string& texto) {
    const std::string& idioma = p[1]; const std::string& ini = p[2];
    bool idiomaOk = (idioma.size() == 2 || (idioma.size() == 5 && idioma[2] == '_'));
    for (size_t i = 0; i < idioma.size(); i++) if (i != 2 && !(idioma[i] >= 'a' && idioma[i] <= 'z')) idiomaOk = false;
    bool iniOk = ini.size() == 14 && ini.find_first_not_of("0123456789") == std::string::npos;
    bool durOk = !p[3].empty() && p[3].size() <= 6 && p[3].find_first_not_of("0123456789") == std::string::npos;
    if (!idiomaOk || !iniOk || !durOk || (p[4] != "auto" && p[4] != "preguntar") || cuerpo.empty()) { texto = "El PC no entendió la transcripción"; return false; }
    // la sesión del PC que empezó a la vez (±2 min): su contexto y su audio
    SYSTEMTIME st{}; st.wYear = (WORD)atoi(ini.substr(0, 4).c_str()); st.wMonth = (WORD)atoi(ini.substr(4, 2).c_str());
    st.wDay = (WORD)atoi(ini.substr(6, 2).c_str()); st.wHour = (WORD)atoi(ini.substr(8, 2).c_str());
    st.wMinute = (WORD)atoi(ini.substr(10, 2).c_str()); st.wSecond = (WORD)atoi(ini.substr(12, 2).c_str());
    SYSTEMTIME utc{}; FILETIME ft{};
    bool fechaOk = TzSpecificLocalTimeToSystemTime(nullptr, &st, &utc) && SystemTimeToFileTime(&utc, &ft);
    SesionPc s; { std::lock_guard<std::mutex> g(g_sesionMx); s = g_sesion; }
    auto aNum = [](const FILETIME& f) { return ((int64_t)f.dwHighDateTime << 32) | f.dwLowDateTime; };
    bool suya = fechaOk && s.inicio.dwHighDateTime && std::llabs(aNum(s.inicio) - aNum(ft)) < 1200000000LL;
    std::wstring dirAudio = suya ? s.dir : L"";
    std::wstring ctx = suya ? ancho(s.contexto) : L"";
    if (dirAudio.empty() && !(suya && !s.yo && !s.todo)) {
        // el puente se reinició o hubo otra sesión después: la grabación se busca en el disco por su hora
        dirAudio = buscarGrabacion(ini);
        if (!dirAudio.empty() && ctx.empty()) ctx = leerTextoW(dirAudio + L"\\contexto.txt", 4096);
    }
    bool conAudio = !dirAudio.empty();
    if (conAudio) {
        // el móvil manda el texto al parar: enviar_audio puede estar aún cerrando esos ficheros (si es la que graba)
        auto esLaQueGraba = [&] { std::lock_guard<std::mutex> g(g_sesionMx); return grabandoAhora() && g_sesion.dir == dirAudio; };
        for (int i = 0; i < 120 && esLaQueGraba(); i++) Sleep(100);
        if (esLaQueGraba()) { conAudio = false; log("La grabación sigue en marcha: la transcripción se guarda sin su audio."); }
    }
    if (ctx.empty()) {   // si no hubo ventana: las palabras clave que pone el móvil en la cabecera
        static const char* marcas[] = {"\n- Palabras clave: ", "\nPalabras clave: "};   // la segunda, la de la app 0.3.0
        for (const char* m : marcas) {
            size_t k = cuerpo.find(m), n = strlen(m);
            if (k == std::string::npos || k >= 4000) continue;
            size_t e = cuerpo.find('\n', k + n);
            ctx = ancho(recortar(cuerpo.substr(k + n, e == std::string::npos ? std::string::npos : e - k - n)));
            break;
        }
    }
    std::wstring id = ancho(idioma);
    for (auto& c : id) c = c == L'_' ? L'-' : (wchar_t)towupper(c);
    std::wstring fecha = ancho(ini.substr(0, 4) + "-" + ini.substr(4, 2) + "-" + ini.substr(6, 2) + " " + ini.substr(8, 2) + "." + ini.substr(10, 2));
    std::wstring nombre = limpiarNombre(id + L" " + fecha + L" (" + duracionTexto(atol(p[3].c_str())) + L")" + (ctx.empty() ? L"" : L" - " + ctx));
    // primero, a pendientes (en disco: si algo falla después, no se pierde)
    std::wstring pend = dirBase() + L"\\pendientes\\" + ancho(ini);
    for (int n = 2; esCarpeta(pend); n++) pend = dirBase() + L"\\pendientes\\" + ancho(ini) + L"-" + std::to_wstring(n);
    SHCreateDirectoryExW(nullptr, pend.c_str(), nullptr);
    if (!escribirFichero(pend + L"\\transcripcion.md", cuerpo) || !escribirFichero(pend + L"\\nombre.txt", u8(nombre))) {
        texto = "El PC no pudo guardar la transcripción"; return false;
    }
    if (conAudio) {
        for (const wchar_t* w : {L"\\yo.wav", L"\\todo.wav"})
            if (GetFileAttributesW((dirAudio + w).c_str()) != INVALID_FILE_ATTRIBUTES) MoveFileExW((dirAudio + w).c_str(), (pend + w).c_str(), MOVEFILE_COPY_ALLOWED);
        DeleteFileW((dirAudio + L"\\contexto.txt").c_str());
        RemoveDirectoryW(dirAudio.c_str());
        std::lock_guard<std::mutex> g(g_sesionMx);
        if (g_sesion.dir == dirAudio) g_sesion.dir.clear();
    }
    log("Transcripción recibida del móvil (" + std::to_string(cuerpo.size()) + " bytes" + (conAudio ? ", con su audio" : "") + ").");
    if (p[4] == "auto") {
        std::wstring dir = carpetaDestino(), base = nombre, md;
        for (int n = 2; GetFileAttributesW((dir + L"\\" + base + L".md").c_str()) != INVALID_FILE_ATTRIBUTES; n++) base = nombre + L" (" + std::to_wstring(n) + L")";
        if (!colocar(pend, dir, base, md, false)) { texto = "No pude dejarla en la carpeta: queda pendiente en el PC"; avisar(L"Transcripción pendiente", L"Pulsa aquí para elegir dónde guardarla", ACC_GUARDAR, pend); return false; }
        avisar(L"Transcripción guardada", base, ACC_ABRIR, md);
        texto = "Guardada en el PC: " + u8(base);
    } else {
        avisar(L"Transcripción lista para guardar", L"Pulsa aquí para elegir dónde: " + nombre, ACC_GUARDAR, pend);
        texto = "En el PC: pulsa el aviso para elegir dónde guardarla";
    }
    return true;
}

// ------------------------------------------------------------------ la bandeja del sistema (1.2.0)
static NOTIFYICONDATAW g_nid{};
static HICON g_iconos[2][2] = {};   // [grabando][en directo]
static bool g_iconoEsGrabando = false;
static int g_ultimaAccion = ACC_NADA;
static std::wstring g_ultimaRuta;

// Un círculo turquesa con tres barras de sonido; grabando, con un punto rojo. En directo (1.8.0), el círculo es rojo
// (y el punto de grabar, blanco).
static HICON crearIcono(bool grabando, bool directo) {
    int n = GetSystemMetrics(SM_CXSMICON);
    BITMAPINFO bi{}; bi.bmiHeader.biSize = sizeof bi.bmiHeader; bi.bmiHeader.biWidth = n; bi.bmiHeader.biHeight = -n;
    bi.bmiHeader.biPlanes = 1; bi.bmiHeader.biBitCount = 32; bi.bmiHeader.biCompression = BI_RGB;
    uint32_t* px = nullptr;
    HBITMAP color = CreateDIBSection(nullptr, &bi, DIB_RGB_COLORS, (void**)&px, nullptr, 0);
    std::vector<uint8_t> ceros((size_t)((n + 15) / 16) * 2 * n, 0);
    HBITMAP mascara = CreateBitmap(n, n, 1, 1, ceros.data());
    if (!color || !mascara || !px) { if (color) DeleteObject(color); if (mascara) DeleteObject(mascara); return LoadIconW(nullptr, IDI_APPLICATION); }
    double c = n / 2.0, r = n / 2.0 - 0.5, s = n / 16.0;
    auto mezclar = [](uint32_t& p, double a, int R, int G, int B) {
        if (a <= 0) return;
        if (a > 1) a = 1;
        double pa = ((p >> 24) & 255) / 255.0, oa = a + pa * (1 - a);
        auto canal = [&](int sh, int v) { double pv = ((p >> sh) & 255) / 255.0; return (int)((v / 255.0 * a + pv * (1 - a)) * 255 + 0.5); };   // premultiplicado
        p = ((uint32_t)(oa * 255 + 0.5) << 24) | (canal(16, R) << 16) | (canal(8, G) << 8) | canal(0, B);
    };
    for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
        uint32_t& p = px[y * n + x]; p = 0;
        double dx = x + 0.5 - c, dy = y + 0.5 - c;
        if (directo) mezclar(p, r - std::sqrt(dx * dx + dy * dy) + 0.5, 225, 30, 40);
        else mezclar(p, r - std::sqrt(dx * dx + dy * dy) + 0.5, 0, 195, 227);
        static const double barras[3][2] = {{-3.5, 2.5}, {0, 4.5}, {3.5, 3.0}};   // x y media altura, en una rejilla de 16
        for (auto& b : barras) if (std::fabs(dx - b[0] * s) <= 1.0 * s && std::fabs(dy) <= b[1] * s) mezclar(p, 1, 255, 255, 255);
        if (grabando) {
            double rx = x + 0.5 - n * 0.78, ry = y + 0.5 - n * 0.78;
            if (directo) mezclar(p, n * 0.24 - std::sqrt(rx * rx + ry * ry) + 0.5, 255, 255, 255);
            else mezclar(p, n * 0.24 - std::sqrt(rx * rx + ry * ry) + 0.5, 255, 60, 40);
        }
    }
    ICONINFO ii{TRUE, 0, 0, mascara, color};
    HICON h = CreateIconIndirect(&ii);
    DeleteObject(color); DeleteObject(mascara);
    return h ? h : LoadIconW(nullptr, IDI_APPLICATION);
}

static void ponerTexto(const std::wstring& t) { wcsncpy_s(g_nid.szTip, t.c_str(), _TRUNCATE); }

static void anadirIcono(HWND h) {
    g_nid = {}; g_nid.cbSize = sizeof g_nid; g_nid.hWnd = h; g_nid.uID = 1;
    g_nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP | NIF_SHOWTIP; g_nid.uCallbackMessage = WM_ICONO;
    g_nid.hIcon = g_iconos[g_iconoEsGrabando][g_enDirecto.load()];
    ponerTexto(L"Old Phone Assistant");
    Shell_NotifyIconW(NIM_ADD, &g_nid);
    g_nid.uVersion = NOTIFYICON_VERSION_4;
    Shell_NotifyIconW(NIM_SETVERSION, &g_nid);
}

static void actualizarIcono() {
    bool grab = grabandoAhora(), dir = g_enDirecto;
    std::wstring t = dir ? L"EN DIRECTO · Old Phone Assistant · " : L"Old Phone Assistant · ";
    if (grab) t += L"grabando en el PC";
    else if (!audioActual().empty()) t += L"transcribiendo";
    else t += g_movilConectado ? L"móvil conectado" : L"esperando al móvil";
    if (g_activo) t += L" · manteniendo activo";
    size_t np = pendientes().size();
    if (np) t += L" · " + std::to_wstring(np) + L" pendiente" + (np > 1 ? L"s" : L"");
    g_nid.uFlags = NIF_TIP | NIF_SHOWTIP | NIF_ICON;
    g_iconoEsGrabando = grab;
    g_nid.hIcon = g_iconos[grab][dir];
    ponerTexto(t);
    Shell_NotifyIconW(NIM_MODIFY, &g_nid);
}

static void abrirSeleccionado(const std::wstring& ruta) {
    PIDLIST_ABSOLUTE pidl = ILCreateFromPathW(ruta.c_str());
    if (pidl) { SHOpenFolderAndSelectItems(pidl, 0, nullptr, 0); ILFree(pidl); }
}

static void guardarConDialogo(std::wstring pend) {
    if (pend.empty() || GetFileAttributesW((pend + L"\\transcripcion.md").c_str()) == INVALID_FILE_ATTRIBUTES) {
        auto v = pendientes();
        if (v.empty()) { avisar(L"Nada que guardar", L"No hay transcripciones pendientes en el PC.", ACC_NADA, L""); return; }
        pend = v[0];
    }
    std::wstring nombre = leerTextoW(pend + L"\\nombre.txt");
    if (nombre.empty()) nombre = L"Transcripción";
    IFileSaveDialog* d = nullptr;
    if (FAILED(CoCreateInstance(CLSID_FileSaveDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&d)))) return;
    COMDLG_FILTERSPEC tipos[] = {{L"Transcripción (Markdown)", L"*.md"}};
    d->SetFileTypes(1, tipos); d->SetDefaultExtension(L"md");
    d->SetTitle(L"Guardar la transcripción (el audio va al lado, con el mismo nombre)");
    d->SetFileName(nombre.c_str());
    IShellItem* c = nullptr;
    if (SUCCEEDED(SHCreateItemFromParsingName(carpetaDestino().c_str(), nullptr, IID_PPV_ARGS(&c)))) { d->SetFolder(c); c->Release(); }
    // sin dueño: así tiene su botón en la barra de tareas (con la ventana oculta como dueña, si se abría detrás no se veía)
    if (SUCCEEDED(d->Show(nullptr))) {
        IShellItem* r = nullptr;
        if (SUCCEEDED(d->GetResult(&r))) {
            PWSTR ruta = nullptr;
            if (SUCCEEDED(r->GetDisplayName(SIGDN_FILESYSPATH, &ruta))) {
                std::wstring p = ruta; CoTaskMemFree(ruta);
                size_t k = p.find_last_of(L'\\');
                std::wstring dir = p.substr(0, k), base = p.substr(k + 1), md;
                if (base.size() > 3 && _wcsicmp(base.c_str() + base.size() - 3, L".md") == 0) base.resize(base.size() - 3);
                if (colocar(pend, dir, base, md, true)) { log("Transcripción guardada en la carpeta elegida."); avisar(L"Transcripción guardada", base, ACC_ABRIR, md); }
                else avisar(L"No se pudo guardar", L"Sigue pendiente: prueba en otra carpeta.", ACC_GUARDAR, pend);
            }
            r->Release();
        }
    }
    d->Release();
}

static void elegirCarpeta() {
    IFileOpenDialog* d = nullptr;
    if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&d)))) return;
    DWORD op = 0; d->GetOptions(&op); d->SetOptions(op | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM);
    d->SetTitle(L"Carpeta para las transcripciones (mejor local, no en OneDrive)");
    IShellItem* c = nullptr;
    if (SUCCEEDED(SHCreateItemFromParsingName(carpetaDestino().c_str(), nullptr, IID_PPV_ARGS(&c)))) { d->SetFolder(c); c->Release(); }
    // sin dueño: así tiene su botón en la barra de tareas (con la ventana oculta como dueña, si se abría detrás no se veía)
    if (SUCCEEDED(d->Show(nullptr))) {
        IShellItem* r = nullptr;
        if (SUCCEEDED(d->GetResult(&r))) {
            PWSTR ruta = nullptr;
            if (SUCCEEDED(r->GetDisplayName(SIGDN_FILESYSPATH, &ruta))) {
                escribirFichero(g_dir + L"\\carpeta.txt", u8(ruta)); CoTaskMemFree(ruta);
                g_carpetaCambiada = true;
                log("Carpeta de transcripciones cambiada.");
            }
            r->Release();
        }
    }
    d->Release();
}

static void hacerAccion(int a, const std::wstring& ruta) {
    if (a == ACC_ABRIR && !ruta.empty()) abrirSeleccionado(ruta);
    else if (a == ACC_GUARDAR) guardarConDialogo(ruta);
    else if (a == ACC_CARPETA) elegirCarpeta();
}

static void menuBandeja(HWND h) {
    HMENU m = CreatePopupMenu();
    size_t np = pendientes().size(); bool grab = grabandoAhora();
    AppendMenuW(m, MF_STRING | (np ? 0 : MF_GRAYED), 1, np ? (L"Guardar la transcripción pendiente… (" + std::to_wstring(np) + L")").c_str() : L"No hay transcripciones pendientes");
    AppendMenuW(m, MF_STRING | (grab ? 0 : MF_GRAYED), 2, L"Parar la grabación");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, 3, L"Abrir la carpeta de transcripciones");
    AppendMenuW(m, MF_STRING, 4, L"Cambiar la carpeta…");
    AppendMenuW(m, MF_STRING, 5, L"Abrir las grabaciones sin guardar");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING | (g_activo ? MF_CHECKED : 0), 7, L"Mantener activo (sin bloqueo ni suspensión)");
    AppendMenuW(m, MF_STRING | (efectosAhora().fondo != "ninguno" ? MF_CHECKED : 0), 8, L"Webcam con el fondo desenfocado");
    AppendMenuW(m, MF_STRING, 9, L"Editar la chuleta de las llamadas…");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, 6, L"Parar el puente");
    POINT pt; GetCursorPos(&pt);
    SetForegroundWindow(h);
    int c = TrackPopupMenu(m, TPM_RETURNCMD | TPM_RIGHTBUTTON | TPM_NONOTIFY, pt.x, pt.y, 0, h, nullptr);
    PostMessageW(h, WM_NULL, 0, 0);
    DestroyMenu(m);
    switch (c) {
        case 1: guardarConDialogo(L""); break;
        case 2: std::thread([] { pararAudioYa(); log("Grabación parada desde la bandeja."); }).detach(); break;
        case 3: ShellExecuteW(nullptr, L"open", carpetaDestino().c_str(), nullptr, nullptr, SW_SHOWNORMAL); break;
        case 4: elegirCarpeta(); break;
        case 5: { std::wstring g = dirBase() + L"\\grabaciones"; SHCreateDirectoryExW(nullptr, g.c_str(), nullptr);
                  ShellExecuteW(nullptr, L"open", g.c_str(), nullptr, nullptr, SW_SHOWNORMAL); break; }
        case 6: SetEvent(g_eventoParar); break;
        case 7: cambiarActivo(!g_activo, "la bandeja"); actualizarIcono(); break;
        case 8: { EfectosWebcam e = efectosAhora(); e.fondo = e.fondo == "ninguno" ? "desenfocar" : "ninguno"; aplicarEfectos(e, "la bandeja"); break; }
        case 9: abrirChuleta(); break;
    }
}

static UINT g_msgBarraCreada = 0;

static LRESULT CALLBACK procBandeja(HWND h, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_ICONO:
            switch (LOWORD(lp)) {
                case NIN_BALLOONUSERCLICK: hacerAccion(g_ultimaAccion, g_ultimaRuta); break;
                case WM_CONTEXTMENU: case NIN_SELECT: case NIN_KEYSELECT: menuBandeja(h); break;
            }
            return 0;
        case WM_AVISO: {
            std::wstring t, x;
            { std::lock_guard<std::mutex> g(g_avisoMx); t = g_avisoTitulo; x = g_avisoTexto; g_ultimaAccion = g_avisoAccion; g_ultimaRuta = g_avisoRuta; }
            g_nid.uFlags = NIF_INFO;
            wcsncpy_s(g_nid.szInfoTitle, t.c_str(), _TRUNCATE);
            wcsncpy_s(g_nid.szInfo, x.c_str(), _TRUNCATE);
            g_nid.dwInfoFlags = NIIF_INFO;
            if (!Shell_NotifyIconW(NIM_MODIFY, &g_nid)) log("No pude enseñar el aviso en la bandeja: " + u8(t) + ".");
            return 0;
        }
        case WM_PEDIR_CARPETA:
            avisar(L"Carpeta de las transcripciones", L"Pulsa aquí para elegirla en el PC", ACC_CARPETA, L"");
            return 0;
        case WM_TIMER: actualizarIcono(); return 0;
        case WM_CLOSE: KillTimer(h, 1); Shell_NotifyIconW(NIM_DELETE, &g_nid); DestroyWindow(h); return 0;
        case WM_DESTROY: PostQuitMessage(0); return 0;
    }
    if (msg == g_msgBarraCreada && g_msgBarraCreada) { anadirIcono(h); return 0; }   // el explorador se reinició
    return DefWindowProcW(h, msg, wp, lp);
}

static void hiloBandeja() {
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
    WNDCLASSW wc{}; wc.lpfnWndProc = procBandeja; wc.hInstance = GetModuleHandleW(nullptr); wc.lpszClassName = L"Note10MandoPuente";
    RegisterClassW(&wc);
    g_msgBarraCreada = RegisterWindowMessageW(L"TaskbarCreated");
    HWND h = CreateWindowExW(0, wc.lpszClassName, L"Old Phone Assistant", 0, 0, 0, 0, 0, nullptr, nullptr, wc.hInstance, nullptr);
    if (!h) { log("No pude crear la ventana de la bandeja."); CoUninitialize(); return; }
    for (int a = 0; a < 2; a++) for (int b = 0; b < 2; b++) g_iconos[a][b] = crearIcono(a != 0, b != 0);
    anadirIcono(h);
    g_ventana = h;
    SetTimer(h, 1, 2000, nullptr);
    if (!pendientes().empty()) avisar(L"Transcripciones pendientes", L"Pulsa aquí para guardar la última", ACC_GUARDAR, L"");
    MSG m;
    while (GetMessageW(&m, nullptr, 0, 0) > 0) { TranslateMessage(&m); DispatchMessageW(&m); }
    g_ventana = nullptr;
    CoUninitialize();
}

static std::string mensajePc() {
    return "{\"t\":\"pc\",\"carpeta\":" + jsonTexto(u8(carpetaDestino())) + "}";
}

// Reto y prueba. Devuelve true si la app demostró la clave.
static bool autenticar(Conexion& c) {
    for (int intento = 0; intento < 2; intento++) {
        std::string reto = aleatorioHex(16);
        std::string m = intento == 0
            ? "{\"t\":\"hola\",\"v\":1,\"puente\":\"" + std::string(VERSION) + "\",\"equipo\":" + jsonTexto(nombreEquipo()) + ",\"reto\":\"" + reto + "\"}"
            : "{\"t\":\"clave_nueva\",\"reto\":\"" + reto + "\"}";
        if (!c.enviar(m)) return false;
        std::string r;
        if (!c.recibir(r)) return false;
        auto p = trocear(r);
        if (p.size() == 2 && p[0] == "prueba" && p[1].size() == 64 &&
            igualesSeguro(p[1], hmacHex(g_clave, "note10mando|v1|" + reto))) return true;
        if (intento == 0) {
            log(p.size() && p[0] == "sin_clave" ? "La app aún no tiene la clave: se la doy por el cable."
                                                : "La app no demostró la clave: se la vuelvo a dar por el cable.");
            if (!darClaveALaApp(c.serie())) return false;
        }
    }
    log("La app no supo demostrar la clave: corto.");
    return false;
}

static void atender(Conexion& c) {
    c.tiempoLectura(4000);
    if (!autenticar(c)) return;
    std::vector<App> apps = leerApps();
    log("Móvil conectado y comprobado; " + std::to_string(apps.size()) + " apps en la lista.");
    if (!c.enviar("{\"t\":\"bienvenido\"}") || !c.enviar(mensajeApps(apps))) return;
    std::vector<Micro> micros = leerMicros();
    std::vector<SalidaAudio> salidas;   // la última lista que vio el móvil (salida0, salida1...)
    std::vector<Proyecto> proyectos;    // ídem, proy0, proy1...
    if (!c.enviar(mensajeMicros(micros)) || !c.enviar(mensajePc())) return;
    g_movilConectado = true;

    std::atomic<bool> fin{false};
    monitor::Hilo mon;                 // el Monitor del PC: solo mientras el móvil tiene su pantalla abierta
    std::atomic<bool> vista{false};    // el móvil enseña la vista previa de su cámara (se vuelve a false con cada enlace)
    std::thread latido([&] {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        std::string ultimaCamara, ultimaChuleta;
        for (int t = 0; !fin && !g_parar; t++) {   // una vuelta cada 100 ms
            bool ok = true;
            if (t % 10 == 0) ok = c.enviar(mensajeEstado());
            if (ok && t % 20 == 5) {   // la chuleta: al conectar y cada vez que se guarda en el PC
                std::string m = mensajeChuleta();
                if (m != ultimaChuleta) { ok = c.enviar(m); ultimaChuleta = m; }
            }
            if (ok && (vista ? t % 3 == 0 : t % 20 == 0)) {
                std::string m = mensajeCamara();
                if (m != ultimaCamara) { ok = c.enviar(m); ultimaCamara = m; }
            }
            if (ok && t % 50 == 0) ok = c.enviar(mensajeRed());
            if (ok && g_carpetaCambiada.exchange(false)) ok = c.enviar(mensajePc());
            if (!ok) { c.cerrar(); break; }
            Sleep(100);
        }
        CoUninitialize();
    });
    c.tiempoLectura(15000);   // la app manda «ping» cada 5 s
    std::string msg;
    while (!g_parar && c.recibir(msg, 4u << 20)) {
        // «transcripcion ...» lleva el texto detrás del primer salto de línea; las demás órdenes, nada
        std::string cuerpo;
        size_t nl = msg.find('\n');
        if (nl != std::string::npos) { cuerpo = msg.substr(nl + 1); msg.resize(nl); }
        auto p = trocear(msg);
        bool valida = !p.empty() && p.size() <= 6;
        for (auto& w : p) valida &= palabraValida(w);
        if (!valida) { log("Orden no válida: descartada."); continue; }
        const std::string& v = p[0];
        if (v == "ping") continue;
        if (nl != std::string::npos && v != "transcripcion") { log("Orden con texto detrás: descartada."); continue; }
        std::string respuesta, texto, extra;
        bool ok = false;
        if (v == "abrir" && p.size() == 2) {
            for (auto& a : apps) if (a.id == p[1]) { ok = abrirApp(a); texto = (ok ? "Abriendo " : "No pude abrir ") + a.nombre; }
            if (texto.empty()) texto = "Esa app no está en la lista del PC";
            log("Orden: abrir " + p[1] + (ok ? "" : " (falló)"));
        } else if (v == "media" && p.size() == 2) {
            WORD vk = p[1] == "play" ? VK_MEDIA_PLAY_PAUSE : p[1] == "siguiente" ? VK_MEDIA_NEXT_TRACK : p[1] == "anterior" ? VK_MEDIA_PREV_TRACK : 0;
            if (vk) { tecla(vk); ok = true; }
        } else if (v == "volumen" && p.size() == 2) {
            int nivel = -1; bool sil = false; leerVolumen(nivel, sil);
            if (p[1] == "subir") { ponerVolumen(nivel + 5); ok = true; }
            else if (p[1] == "bajar") { ponerVolumen(nivel - 5); ok = true; }
            else if (p[1].size() <= 3 && p[1].find_first_not_of("0123456789") == std::string::npos) { ponerVolumen(atoi(p[1].c_str())); ok = true; }
        } else if (v == "silencio" && p.size() == 2 && p[1] == "cambiar") {
            cambiarSilencio(); ok = true;
        } else if (v == "vista" && p.size() == 2 && (p[1] == "si" || p[1] == "no")) {
            vista = p[1] == "si";
            log("Orden: vista " + p[1]);
            continue;
        } else if (v == "monitor" && p.size() == 2 && (p[1] == "empezar" || p[1] == "parar")) {
            if (p[1] == "empezar") mon.empezar(nombreEquipo(), [&c](const std::string& m) { return c.enviar(m); });
            else mon.parar();
            log("Orden: monitor " + p[1]);
            continue;
        } else if (v == "activo" && p.size() == 2 && (p[1] == "si" || p[1] == "no")) {
            cambiarActivo(p[1] == "si", "el móvil");
            ok = true;
            texto = g_activo ? "Mantener activo: encendido (el ratón se moverá solo cuando el portátil lleve 50 s quieto)"
                             : "Mantener activo: apagado";
        } else if (v == "energia" && p.size() == 2) {
            ok = ponerModoEnergia(p[1]);
            const char* nombre = p[1] == "eficiencia" ? "Eficiencia" : p[1] == "rendimiento" ? "Rendimiento" : "Equilibrado";
            texto = ok ? std::string("Modo de energía: ") + nombre : "No pude cambiar el modo de energía";
            log("Orden: energia " + p[1] + (ok ? "" : " (falló)"));
        } else if (v == "camara" && p.size() == 3 && p[1] == "fondo" && (p[2] == "ninguno" || p[2] == "desenfocar" || p[2] == "reflex")) {
            // 1.7.0: el hilo del fondo arranca o para el ayudante (tarda unos segundos: no se espera aquí)
            bool antes = g_conAyudante;
            EfectosWebcam e = efectosAhora();
            e.fondo = p[2];
            aplicarEfectos(e, "el móvil");
            ok = true;
            texto = p[2] == "desenfocar" ? "Fondo desenfocado" : p[2] == "reflex" ? "Fondo de cámara réflex" : "Sin fondo";
            if (!antes && g_conAyudante) texto += ": preparando la webcam…";
            else if (antes && !g_conAyudante) texto += ": la webcam vuelve al asistente…";
            c.enviar(mensajeCamara());
        } else if (v == "camara" && p.size() == 4 && p[1] == "efecto") {
            // 1.8.0: los efectos los calcula el móvil; con alguno encendido la webcam la sirve webcam_fondo
            bool antes = g_conAyudante;
            EfectosWebcam e = efectosAhora();
            const std::string& q = p[2];
            const std::string& x = p[3];
            bool sn = x == "si" || x == "no", si = x == "si";
            if (q == "encuadre" && sn) { e.encuadre = si; texto = si ? "Encuadre automático encendido" : "Encuadre automático apagado"; }
            else if (q == "cara" && sn) { e.cara = si; texto = si ? "Exposición por la cara encendida" : "Exposición por la cara apagada"; }
            else if (q == "ruido" && sn) { e.ruido = si; texto = si ? "Menos ruido encendido" : "Menos ruido apagado"; }
            else if (q == "luz" && !x.empty() && x.size() <= 3 && x.find_first_not_of("0123456789") == std::string::npos) {
                e.luz = std::min(100, atoi(x.c_str()));
                texto = e.luz ? "Luz de relleno al " + std::to_string(e.luz) + " %" : "Luz de relleno apagada";
            } else { log("Orden de efecto no válida: descartada."); continue; }
            aplicarEfectos(e, "el móvil");
            ok = true;
            if (!antes && g_conAyudante) texto += ": preparando la webcam…";
            else if (antes && !g_conAyudante) texto += ": la webcam vuelve al asistente…";
            c.enviar(mensajeCamara());
        } else if (v == "chuleta" && p.size() == 2 && p[1] == "editar") {
            ok = abrirChuleta();
            texto = ok ? "Chuleta abierta en el PC (Bloc de notas)" : "No pude abrir la chuleta en el PC";
            log(std::string("Orden: chuleta editar") + (ok ? "" : " (falló)"));
        } else if (v == "retorno" && p.size() == 2 && (p[1] == "empezar" || p[1] == "parar" || p[1] == "siguiente")) {
            if (p[1] == "empezar") ok = arrancarRetorno(c.serie(), texto);   // si va bien, el móvil enseña lo suyo: sin texto
            else if (p[1] == "parar") { pararRetorno(); ok = true; }
            else ok = siguienteRetorno();
            log("Orden: retorno " + p[1] + (ok ? "" : " (falló)"));
        } else if (v == "camara" && p.size() == 3 && p[1] == "4k" && (p[2] == "si" || p[2] == "no")) {
            ok = poner4k(p[2] == "si");
            bool enUso = g_enDirecto;
            if (ok && dllCon4k()) g_4kPendiente = true;   // hiloDirecto rehace la cámara en cuanto nadie la usa
            texto = !ok ? "No pude guardar el ajuste del 4K"
                  : !dllCon4k() ? "Guardado: valdrá cuando se instale la cámara nueva en Windows"
                  : enUso ? (p[2] == "si" ? "4K guardado: valdrá al terminar la llamada (ahora no se corta nada)"
                                          : "Sin 4K guardado: valdrá al terminar la llamada (ahora no se corta nada)")
                  : p[2] == "si" ? "4K ofrecido a Windows: elígelo en la app que use la cámara"
                  : "Sin 4K: como mucho 1080p";
            log("Orden: camara 4k " + p[2] + (ok ? "" : " (falló)"));
            c.enviar(mensajeCamara());
        } else if (v == "camara" && p.size() == 2 && (p[1] == "usar" || p[1] == "dejar") && g_conAyudante) {
            // con fondo, la webcam la lleva webcam_fondo: «Usar» y «Dejar» van a él, no al asistente
            bool usar = p[1] == "usar";
            ok = senalFondo(usar ? 1 : 2);
            texto = !ok ? "El fondo desenfocado aún no está funcionando" : usar ? "Webcam puesta en Windows (con fondo)" : "Webcam quitada de Windows";
            log("Orden: camara " + p[1] + " (con fondo)" + (ok ? "" : " (el ayudante no está)"));
            Sleep(300);
            c.enviar(mensajeCamara());
        } else if ((v == "camara" && p.size() >= 2) || (v == "movil" && p.size() == 2 && p[1] == "apagar_pantalla")) {
            // órdenes para el asistente de la webcam, siempre de una lista cerrada
            const std::string& a = p[1];
            const std::string b = p.size() == 3 ? p[2] : "";
            std::string sino = b == "si" ? "true" : b == "no" ? "false" : "";
            std::string cuerpo;
            if (v == "movil") cuerpo = "{\"accion\":\"apagar_pantalla\"}";
            else if ((a == "usar" || a == "dejar" || a == "fotos") && p.size() == 2) cuerpo = "{\"accion\":\"" + a + "\"}";
            else if (a == "lente" && (b == "back" || b == "wide" || b == "front")) cuerpo = "{\"accion\":\"ajustes\",\"camara\":\"" + b + "\"}";
            else if (a == "girar" && (b == "0" || b == "180")) cuerpo = "{\"accion\":\"ajustes\",\"girar\":" + b + "}";
            else if ((a == "espejo" || a == "fps60" || a == "giro_auto") && !sino.empty()) cuerpo = "{\"accion\":\"ajustes\",\"" + a + "\":" + sino + "}";
            if (cuerpo.empty()) { log("Orden de cámara no válida: descartada."); continue; }
            std::string r;
            int cod = pedirAsistente(true, cuerpo, r, a == "usar" ? 30000 : 10000);
            ok = cod == 200 && r.find("\"ok\"") != std::string::npos;
            log("Orden: " + v + " " + a + (b.empty() ? "" : " " + b) + (ok ? "" : " (el asistente no dijo ok)"));
            if (cod == 0) texto = "El asistente de la webcam no está funcionando en el portátil";
            else if (!ok) texto = "El asistente contestó: " + r.substr(0, 120);
            else if (a == "usar") texto = "Webcam puesta en Windows";
            else if (a == "dejar") texto = "Webcam quitada de Windows";
            else if (a == "fotos") texto = "Buscando fotos nuevas…";
            c.enviar(mensajeCamara());
        } else if (v == "micro" && p.size() == 3 && p[1] == "silencio" && (p[2] == "si" || p[2] == "no")) {
            int r = microsSilencio(p[2] == "si" ? 1 : 0);
            ok = r == (p[2] == "si" ? 1 : 0);
            texto = r < 0 ? "No hay micrófonos en el portátil" : r == 1 ? "Micrófono silenciado" : "Micrófono activado";
            log("Orden: micro silencio " + p[2] + (ok ? "" : " (falló)"));
        } else if (v == "salida" && p.size() >= 2) {
            std::wstring actual;
            if (p[1] == "lista" && p.size() == 2) { salidas = leerSalidas(actual); c.enviar(mensajeSalidas(salidas, actual)); continue; }
            size_t k = 0;
            if (p[1] != "elegir" || p.size() != 3 || !indiceLista(p[2], "salida", salidas.size(), k)) { log("Orden de salida de audio no válida: descartada."); continue; }
            ok = ponerSalida(salidas[k].id);
            texto = ok ? "Sonido por " + salidas[k].nombre : "No pude cambiar la salida de audio";
            log("Orden: salida elegir " + p[2] + (ok ? "" : " (falló)"));
            salidas = leerSalidas(actual);
            c.enviar(mensajeSalidas(salidas, actual));
        } else if (v == "pc" && p.size() == 2 && p[1] == "bloquear") {
            ok = LockWorkStation() != FALSE;
            texto = ok ? "PC bloqueado" : "No pude bloquear el PC";
            log(std::string("Orden: pc bloquear") + (ok ? "" : " (falló)"));
        } else if (v == "diapo" && p.size() == 2) {
            const std::string& a = p[1];
            WORD vk = a == "siguiente" ? VK_NEXT : a == "anterior" ? VK_PRIOR : (a == "empezar" || a == "actual") ? VK_F5 :
                      a == "negro" ? (WORD)'B' : a == "salir" ? VK_ESCAPE : 0;
            if (!vk) { log("Orden de presentación no válida: descartada."); continue; }
            teclaPresentacion(vk, a == "actual");
            continue;   // sin aviso: una por diapositiva sería un incordio
        } else if (v == "vscode" && p.size() >= 2) {
            if (p[1] == "lista" && p.size() == 2) { proyectos = leerProyectos(); c.enviar(mensajeProyectos(proyectos)); log("VS Code: " + std::to_string(proyectos.size()) + " proyectos recientes."); continue; }
            size_t k = 0;
            if (p[1] != "abrir" || p.size() != 3 || !indiceLista(p[2], "proy", proyectos.size(), k)) { log("Orden de VS Code no válida: descartada."); continue; }
            ok = abrirProyecto(proyectos[k]);
            texto = (ok ? "Abriendo " : "No pude abrir ") + proyectos[k].nombre + " en VS Code";
            log("Orden: vscode abrir " + p[2] + (ok ? "" : " (falló)"));
        } else if (v == "micro" && p.size() >= 2) {
            if (p[1] == "lista" && p.size() == 2) { micros = leerMicros(); c.enviar(mensajeMicros(micros)); continue; }
            if (p[1] != "elegir" || p.size() != 3) { log("Orden de micrófono no válida: descartada."); continue; }
            if (p[2] == "defecto" || p[2] == "ninguno") { guardarMicro(p[2]); ok = true; texto = p[2] == "ninguno" ? "Sin micrófono: todo será «el resto»" : "«Yo» = el micrófono predeterminado de Windows"; }
            else if (p[2].rfind("micro", 0) == 0 && p[2].size() == 6 && isdigit((unsigned char)p[2][5]) && (size_t)(p[2][5] - '0') < micros.size()) {
                const Micro& m = micros[p[2][5] - '0']; guardarMicro(m.id); ok = true; texto = "«Yo» = " + m.nombre;
            } else { log("Micrófono desconocido: descartado."); continue; }
            log("Orden: micro elegir " + p[2]);
            c.enviar(mensajeMicros(micros));
        } else if (v == "transcripcion" && p.size() == 5 && nl != std::string::npos) {
            ok = recibirTranscripcion(p, cuerpo, texto);
        } else if (v == "carpeta" && p.size() == 2 && p[1] == "elegir") {
            if (HWND h = g_ventana.load()) { PostMessageW(h, WM_PEDIR_CARPETA, 0, 0); ok = true; texto = "En el PC: pulsa el aviso para elegir la carpeta"; }
            else texto = "El PC no tiene el icono de la bandeja";
            log("Orden: carpeta elegir");
        } else if (v == "transcribir" && p.size() >= 2) {
            if (p[1] == "empezar" && p.size() >= 3 && p.size() <= 5 && (p[2] == "navegador" || p[2] == "teams" || p[2] == "sistema" || p[2] == "prueba")) {
                bool gy = false, gt = false, malo = false;
                for (size_t i = 3; i < p.size(); i++) { if (p[i] == "grabar_yo") gy = true; else if (p[i] == "grabar_todo") gt = true; else malo = true; }
                if (malo) { log("Orden de transcripción no válida: descartada."); continue; }
                std::string microUsado;
                ok = empezarAudio(c.serie(), p[2], texto, microUsado, gy, gt);
                if (ok) extra = ",\"micro\":" + jsonTexto(microUsado);
                log("Orden: transcribir empezar " + p[2] + (ok ? "" : " (no: " + texto + ")"));
            } else if (p[1] == "parar" && p.size() == 2) {
                pararAudioLuego(10000); ok = true;
                log("Orden: transcribir parar");
            } else { log("Orden de transcripción no válida: descartada."); continue; }
            c.enviar(mensajeEstado());
        } else {
            log("Orden desconocida: " + v);
            continue;
        }
        if (!texto.empty())
            c.enviar("{\"t\":\"hecho\",\"orden\":" + jsonTexto(v) + ",\"ok\":" + (ok ? "true" : "false") + ",\"texto\":" + jsonTexto(texto) + extra + "}");
        if (v == "volumen" || v == "silencio" || v == "energia" || v == "activo" || v == "micro" || v == "salida") c.enviar(mensajeEstado());
    }
    fin = true;
    g_movilConectado = false;
    c.cerrar();
    mon.parar();
    pararRetorno();   // sin enlace no hay pantalla de llamada que lo enseñe
    latido.join();
    log(grabandoAhora() ? "Móvil desconectado; la grabación sigue en el portátil." : "Móvil desconectado.");
}

static SOCKET conectarLocal(uint16_t puerto) {
    // sin herencia: un hijo (adb, enviar_audio) no debe quedarse con la conexión abierta
    SOCKET s = WSASocketW(AF_INET, SOCK_STREAM, IPPROTO_TCP, nullptr, 0, WSA_FLAG_OVERLAPPED | WSA_FLAG_NO_HANDLE_INHERIT);
    if (s == INVALID_SOCKET) return s;
    sockaddr_in a{}; a.sin_family = AF_INET; a.sin_port = htons(puerto);
    inet_pton(AF_INET, "127.0.0.1", &a.sin_addr);
    if (connect(s, (sockaddr*)&a, sizeof a) != 0) { closesocket(s); return INVALID_SOCKET; }
    int uno = 1; setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char*)&uno, sizeof uno);
    return s;
}

static bool esperar(DWORD ms) { return WaitForSingleObject(g_eventoParar, ms) == WAIT_OBJECT_0; }

// ------------------------------------------------------------------ sin cable (1.8.4)
// 1.9.0: el 5555 solo se abre si existe abrir_5555.txt junto al puente (lo crea quien lo quiera; el instalador no).
// La «WiFi de siempre» (adb tcpip 5555) queda abierta en cualquier red a la que se conecte el móvil hasta que se
// reinicie, así que no va encendida de serie. Sin ella, el mando funciona igual por la depuración inalámbrica; la
// webcam del asistente por WiFi sí la necesita.
static bool quiere5555() {
    return GetFileAttributesW((g_dir + L"\\abrir_5555.txt").c_str()) != INVALID_FILE_ATTRIBUTES;
}

static bool pareceIp(const std::string& s) {
    int puntos = 0;
    for (char c : s) { if (c == '.') puntos++; else if (!isdigit((unsigned char)c)) return false; }
    return puntos == 3 && s.size() >= 7;
}

// Los «ip:puerto» de la depuración inalámbrica del móvil que se anuncian en la red; solo el servicio que lleva su número
// de serie en el nombre (adb-<serie>-xxxx), nada más de la red. adb guarda un rato los anuncios viejos (cada vez
// que se enciende cambia el puerto), así que puede haber varios y solo uno vale. Sin móvil adoptado, ninguno.
static std::vector<std::string> inalambricasAnunciadas() {
    std::vector<std::string> v;
    if (g_serieMovil.empty()) return v;
    Salida r;
    if (!adb(L"mdns services", r, {}, 8000) || r.codigo != 0) return v;
    std::string marca = std::string("adb-") + g_serieMovil + "-";
    size_t i = 0;
    while (i < r.texto.size()) {
        size_t j = r.texto.find('\n', i);
        std::string l = recortar(r.texto.substr(i, j == std::string::npos ? std::string::npos : j - i));
        i = j == std::string::npos ? r.texto.size() : j + 1;
        if (l.rfind(marca, 0) != 0 || l.find("_adb-tls-connect._tcp") == std::string::npos) continue;
        std::string dir = l.substr(l.find_last_of(" \t") + 1);
        size_t p = dir.rfind(':');
        if (p != std::string::npos && pareceIp(dir.substr(0, p)) && std::find(v.begin(), v.end(), dir) == v.end()) v.push_back(dir);
    }
    return v;
}

// La IP del móvil en la WiFi, preguntándole a él (vale para cualquier forma de conexión).
static std::string ipDelNote(const std::wstring& serie) {
    Salida r;
    if (!adb(L"-s " + serie + L" shell ip -f inet addr show wlan0", r, {}, 8000) || r.codigo != 0) return {};
    size_t i = r.texto.find("inet ");
    if (i == std::string::npos) return {};
    i += 5;
    size_t j = r.texto.find('/', i);
    std::string ip = j == std::string::npos ? std::string() : r.texto.substr(i, j - i);
    return pareceIp(ip) ? ip : std::string();
}

// Solo la IP que tiene guardada el asistente (ip_movil), para avisar si no coincide: él solo usa esa.
static std::string ipDelAsistente() {
    FILE* f = _wfopen((g_dir + L"\\..\\..\\asistente_ajustes.json").c_str(), L"rb");
    if (!f) return {};
    std::string t; char b[4096]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0 && t.size() < 65536) t.append(b, n);
    fclose(f);
    size_t i = t.find("\"ip_movil\"");
    if (i == std::string::npos || (i = t.find(':', i)) == std::string::npos || (i = t.find('"', i)) == std::string::npos) return {};
    size_t j = t.find('"', i + 1);
    std::string ip = j == std::string::npos ? std::string() : t.substr(i + 1, j - i - 1);
    return pareceIp(ip) ? ip : std::string();
}

// Vuelve a abrir la depuración por WiFi de siempre (5555): por la depuración inalámbrica (y luego la suelta) o, si el
// Note ha entrado por el cable con el 5555 cerrado (tras un reinicio el cable roto a veces sí funciona), por el cable,
// para que el asistente tenga la WiFi lista cuando el cable falle (él mantiene las dos y salta a la WiFi).
static bool abrir5555(const std::wstring& inalambrica, bool porCable = false) {
    if (!esElMovil(inalambrica)) { log("La conexión " + u8(inalambrica) + " no es el móvil del puente: no la uso."); return false; }
    std::string ip = ipDelNote(inalambrica);
    if (ip.empty()) { log("No sé la IP del móvil en la WiFi: no abro el 5555."); return false; }
    Salida r;
    adb(L"-s " + inalambrica + L" tcpip 5555", r, {}, 10000);
    if (esperar(4000)) return false;
    std::wstring w = ancho(ip + ":5555");
    for (int k = 0; k < 5; k++) {
        Salida c;
        adb(L"connect " + w, c, {}, 10000);
        if (esperar(2000)) return false;
        if (esElMovil(w)) {
            if (porCable) {
                log("Depuración por WiFi de siempre abierta otra vez (" + ip + ":5555) por el cable, por si el cable falla.");
            } else {
                Salida d;
                adb(L"disconnect " + inalambrica, d, {}, 8000);   // que no haya dos caminos al mismo móvil
                log("Depuración por WiFi de siempre abierta otra vez (" + ip + ":5555), sin cable.");
            }
            std::string delAsistente = ipDelAsistente();
            if (!delAsistente.empty() && delAsistente != ip)
                log("Ojo: el asistente de la webcam busca el móvil en " + delAsistente + " y ahora está en " + ip +
                    "; la webcam no volverá hasta que el asistente aprenda la IP nueva.");
            return true;
        }
    }
    log(porCable ? "El puerto 5555 no respondió; sigo por el cable."
                 : "El puerto 5555 no respondió; sigo por la depuración inalámbrica (el mando va, la webcam no).");
    return false;
}

// El 5555 abierto según el propio móvil.
static bool tiene5555(const std::wstring& serie) {
    Salida r;
    return adb(L"-s " + serie + L" shell getprop service.adb.tcp.port", r, {}, 6000) && recortar(r.texto) == "5555";
}

static void bucle() {
    std::wstring serie;
    ULONGLONG ultimaBusqueda = 0;
    bool avisadoSinMovil = false;
    ULONGLONG ultimoMdns = 0;          // la red se mira como mucho cada 10 s
    std::string anunciadaVista;        // para apuntar solo los cambios
    std::wstring inalambricaProbada;   // el 5555 se intenta una vez por conexión inalámbrica...
    ULONGLONG ultimo5555 = 0;          // ...y otra a los 10 min si falló (cada intento reinicia el adb del móvil)
    std::wstring cableProbado;         // por el cable, lo mismo: se mira una vez por conexión y cada 10 min
    ULONGLONG ultimoCable = 0;
    while (!g_parar) {
        // el reenvío de adb se pierde si el móvil se desconecta: se busca el Note y se pone otra vez
        if (serie.empty() || GetTickCount64() - ultimaBusqueda > 30000) {
            ultimaBusqueda = GetTickCount64();
            std::wstring s = buscarNote();
            if (s.empty()) {
                if (!avisadoSinMovil) log("Esperando al móvil (cable o depuración por WiFi)…");
                avisadoSinMovil = true; serie.clear();
                // 1.8.4: sin cable, la app enciende la depuración inalámbrica al arrancar el móvil; si se anuncia, a ella
                if (GetTickCount64() - ultimoMdns > 10000) {
                    ultimoMdns = GetTickCount64();
                    bool conectada = false;
                    for (const std::string& a : inalambricasAnunciadas()) {
                        Salida c;
                        adb(L"connect " + ancho(a), c, {}, 10000);
                        if (c.texto.find("connected to") == std::string::npos) continue;   // anuncio viejo: puerto cerrado
                        if (a != anunciadaVista) log("El móvil tiene encendida la depuración inalámbrica (" + a + "): conectado sin cable.");
                        anunciadaVista = a;
                        conectada = true;
                        break;
                    }
                    if (conectada) { ultimaBusqueda = 0; if (esperar(1000)) break; continue; }
                }
                if (esperar(5000)) break;
                continue;
            }
            avisadoSinMovil = false;
            if (esInalambrica(u8(s)) && quiere5555() && (s != inalambricaProbada || GetTickCount64() - ultimo5555 > 600000)) {
                inalambricaProbada = s; ultimo5555 = GetTickCount64();
                if (abrir5555(s)) { ultimaBusqueda = 0; continue; }   // se busca otra vez y sale el 5555
                if (g_parar) break;
            }
            if (preferencia(u8(s)) == 0 && quiere5555() && (s != cableProbado || GetTickCount64() - ultimoCable > 600000)) {
                cableProbado = s; ultimoCable = GetTickCount64();
                if (!tiene5555(s) && abrir5555(s, true)) { ultimaBusqueda = 0; if (esperar(2000)) break; continue; }
                if (g_parar) break;
            }
            Salida r;
            adb(L"-s " + s + L" forward tcp:" + std::to_wstring(PUERTO_CONTROL) + L" " + SOCKET_CONTROL, r);
            if (r.codigo != 0) { log("adb forward falló: " + recortar(r.texto).substr(0, 200)); serie.clear(); if (esperar(5000)) break; continue; }
            if (s != serie) log("Móvil encontrado (" + u8(s) + "); esperando a que se abra la app.");
            serie = s;
        }
        SOCKET s = conectarLocal(PUERTO_CONTROL);
        if (s == INVALID_SOCKET) { ultimaBusqueda = 0; if (esperar(2000)) break; continue; }
        {
            Conexion c(s, serie);
            atender(c);   // si la app no está abierta, adb cierra enseguida y vuelve aquí
        }
        DWORD extra = g_esperaExtra.exchange(0);
        if (esperar(1500 + extra)) break;
    }
}

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR linea, int) {
    wchar_t ruta[MAX_PATH]; GetModuleFileNameW(nullptr, ruta, MAX_PATH);
    PathRemoveFileSpecW(ruta);
    g_dir = ruta;
    wchar_t completa[MAX_PATH];
    GetFullPathNameW((g_dir + L"\\..\\..\\scrcpy-win64-v5.0.1\\adb.exe").c_str(), MAX_PATH, completa, nullptr);
    g_adb = completa;

    g_eventoParar = CreateEventW(nullptr, TRUE, FALSE, L"Local\\Note10PuenteParar");
    if (linea && wcsstr(linea, L"--parar")) { SetEvent(g_eventoParar); return 0; }
    HANDLE unico = CreateMutexW(nullptr, FALSE, L"Local\\Note10Puente");
    if (GetLastError() == ERROR_ALREADY_EXISTS) return 0;
    ResetEvent(g_eventoParar);

    WSADATA w; WSAStartup(MAKEWORD(2, 2), &w);
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    log(std::string("=== Puente ") + VERSION + " (pid " + std::to_string(GetCurrentProcessId()) + ") ===");
    if (GetFileAttributesW(g_adb.c_str()) == INVALID_FILE_ATTRIBUTES) { log("No encuentro adb.exe: " + u8(g_adb)); return 1; }
    if (!cargarClave()) { log("No pude leer ni crear la clave del enlace."); return 1; }
    cargarSerieMovil();
    log(g_serieMovil.empty() ? std::string("Sin móvil adoptado todavía: hace falta conectarlo una vez por cable (o emparejar_wifi.ps1).")
                             : "Móvil del puente: " + g_serieMovil + (quiere5555() ? " (con la WiFi de siempre, 5555)." : "."));

    g_trabajo = CreateJobObjectW(nullptr, nullptr);
    if (g_trabajo) {
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION li{};
        li.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        SetInformationJobObject(g_trabajo, JobObjectExtendedLimitInformation, &li, sizeof li);
    }

    // el fondo de la webcam: lo último elegido (fondo.txt)
    g_fondoCambio = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    {
        EfectosWebcam e = leerEfectos();
        { std::lock_guard<std::mutex> g(g_efMx); g_ef = e; }
        g_conAyudante = necesitaAyudante(e);
        if (g_conAyudante) log("Webcam con fondo «" + e.fondo + "» o efectos (lo último elegido).");
    }

    std::thread vigia([] { WaitForSingleObject(g_eventoParar, INFINITE); g_parar = true; if (g_fondoCambio) SetEvent(g_fondoCambio); });
    std::thread bandeja(hiloBandeja);
    std::thread activo(hiloActivo);
    std::thread fondo(hiloFondo);
    std::thread directo(hiloDirecto);
    bucle();
    g_parar = true;
    SetEvent(g_eventoParar);
    vigia.join();
    activo.join();
    directo.join();
    pararRetorno();
    fondo.join();     // para el fondo con su orden: la webcam vuelve al asistente
    pararAudioYa();   // con la orden de parar: cierra bien la grabación si la había
    for (int i = 0; i < 50 && !g_ventana.load() && bandeja.joinable(); i++) Sleep(20);
    if (HWND h = g_ventana.load()) PostMessageW(h, WM_CLOSE, 0, 0);
    bandeja.join();
    if (g_trabajo) CloseHandle(g_trabajo);
    log("Puente parado.");
    CoUninitialize();
    WSACleanup();
    CloseHandle(unico);
    return 0;
}
