// monitor.h: el «Monitor del PC» del mando del Note (puente 1.4.0, 8-12-2026). Uso personal.
//
// Lo incluye puente.cpp después de definir u8(), jsonTexto() y recortar(). Todo se lee SIN administrador:
//   - ficha (una vez al abrir la pantalla): nombre, fabricante y modelo (BIOS, en el registro), procesador, núcleos e
//     hilos, RAM, gráficas (DXGI), Windows (registro), disco de C: (IOCTL_STORAGE_QUERY_PROPERTY, abierto sin
//     permiso de lectura) y salud de la batería (WinRT).
//   - muestra (cada segundo, solo con la pantalla abierta): CPU total, por núcleo y GHz; temperaturas (zonas
//     térmicas ACPI); consumo de la CPU (RAPL, «Energy Meter»); GPU; RAM; red (bytes de las tarjetas físicas); disco
//     (lectura, escritura y % activo); batería (%, enchufe y vatios); procesos que más gastan y tiempo encendido.
// Los contadores van por su nombre en inglés (PdhAddEnglishCounterW): no dependen del idioma de Windows.
// El móvil no manda nada más que «monitor empezar» o «monitor parar»; aquí no se escribe nada en el PC.

#pragma once
#include <pdh.h>
#include <pdhmsg.h>
#include <dxgi.h>
#include <winioctl.h>
#include <winrt/Windows.Devices.Power.h>
#include <cmath>
#include <functional>
#pragma comment(lib, "pdh.lib")
#pragma comment(lib, "dxgi.lib")

namespace monitor {

inline std::string num(double v, int dec = 1) {
    if (!std::isfinite(v)) return "null";
    char b[48];
    snprintf(b, sizeof b, "%.*f", dec, v);
    return b;
}

inline std::wstring regTexto(const wchar_t* ruta, const wchar_t* valor) {
    wchar_t b[512];
    DWORD n = sizeof b;
    if (RegGetValueW(HKEY_LOCAL_MACHINE, ruta, valor, RRF_RT_REG_SZ, nullptr, b, &n) != ERROR_SUCCESS) return L"";
    std::wstring s, r(b);
    for (wchar_t c : r) if (!(c == L' ' && (s.empty() || s.back() == L' '))) s += c;   // sin espacios repetidos
    while (!s.empty() && s.back() == L' ') s.pop_back();
    return s;
}

inline DWORD regNumero(const wchar_t* ruta, const wchar_t* valor) {
    DWORD v = 0, n = sizeof v;
    return RegGetValueW(HKEY_LOCAL_MACHINE, ruta, valor, RRF_RT_REG_DWORD, nullptr, &v, &n) == ERROR_SUCCESS ? v : 0;
}

// Núcleos (y cuántos son de rendimiento y de eficiencia en las CPU híbridas) e hilos.
inline void nucleosHilos(int& nucleos, int& p, int& e, int& hilos) {
    nucleos = p = e = 0;
    hilos = (int)GetActiveProcessorCount(ALL_PROCESSOR_GROUPS);
    DWORD n = 0;
    GetLogicalProcessorInformationEx(RelationProcessorCore, nullptr, &n);
    if (!n) return;
    std::vector<uint8_t> b(n);
    if (!GetLogicalProcessorInformationEx(RelationProcessorCore, (PSYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX)b.data(), &n)) return;
    std::vector<int> clases;
    for (DWORD o = 0; o < n;) {
        auto* x = (PSYSTEM_LOGICAL_PROCESSOR_INFORMATION_EX)(b.data() + o);
        clases.push_back(x->Processor.EfficiencyClass);
        o += x->Size;
    }
    nucleos = (int)clases.size();
    int alta = clases.empty() ? 0 : *std::max_element(clases.begin(), clases.end());
    if (alta > 0) for (int c : clases) (c == alta ? p : e)++;   // con una sola clase no hay P y E
}

inline std::string graficas() {
    std::string r = "[";
    IDXGIFactory1* f = nullptr;
    if (SUCCEEDED(CreateDXGIFactory1(__uuidof(IDXGIFactory1), (void**)&f))) {
        IDXGIAdapter1* a = nullptr;
        bool primera = true;
        std::vector<LUID> vistas;   // la misma gráfica puede salir dos veces (una por cada salida de vídeo)
        for (UINT i = 0; f->EnumAdapters1(i, &a) != DXGI_ERROR_NOT_FOUND; i++) {
            DXGI_ADAPTER_DESC1 d;
            bool repetida = false;
            if (SUCCEEDED(a->GetDesc1(&d)))
                for (auto& l : vistas) repetida |= l.LowPart == d.AdapterLuid.LowPart && l.HighPart == d.AdapterLuid.HighPart;
            // en este portátil la Radeon sale dos veces con distinto LUID: mismo nombre y misma memoria = la misma
            if (!repetida && r.find(jsonTexto(u8(d.Description)) + ",\"vram\":" + std::to_string((unsigned long long)d.DedicatedVideoMemory) + ",") != std::string::npos)
                repetida = true;
            if (!repetida && SUCCEEDED(a->GetDesc1(&d)) && !(d.Flags & DXGI_ADAPTER_FLAG_SOFTWARE)) {
                vistas.push_back(d.AdapterLuid);
                if (!primera) r += ",";
                primera = false;
                r += "{\"nombre\":" + jsonTexto(u8(d.Description)) + ",\"vram\":" + std::to_string((unsigned long long)d.DedicatedVideoMemory) +
                     ",\"compartida\":" + std::to_string((unsigned long long)d.SharedSystemMemory) + "}";
            }
            a->Release();
        }
        f->Release();
    }
    return r + "]";
}

// El disco donde está C: (modelo y tipo de conexión), sin abrirlo para leer: basta con pedirle sus propiedades.
inline void discoDeC(std::string& modelo, std::string& bus) {
    DWORD numero = 0;
    HANDLE v = CreateFileW(L"\\\\.\\C:", 0, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, 0, nullptr);
    if (v != INVALID_HANDLE_VALUE) {
        STORAGE_DEVICE_NUMBER sdn{};
        DWORD n = 0;
        if (DeviceIoControl(v, IOCTL_STORAGE_GET_DEVICE_NUMBER, nullptr, 0, &sdn, sizeof sdn, &n, nullptr)) numero = sdn.DeviceNumber;
        CloseHandle(v);
    }
    std::wstring ruta = L"\\\\.\\PhysicalDrive" + std::to_wstring(numero);
    HANDLE h = CreateFileW(ruta.c_str(), 0, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    STORAGE_PROPERTY_QUERY q{};
    q.PropertyId = StorageDeviceProperty;
    q.QueryType = PropertyStandardQuery;
    std::vector<uint8_t> b(4096);
    DWORD n = 0;
    if (DeviceIoControl(h, IOCTL_STORAGE_QUERY_PROPERTY, &q, sizeof q, b.data(), (DWORD)b.size() - 1, &n, nullptr) && n >= sizeof(STORAGE_DEVICE_DESCRIPTOR)) {
        b[n] = 0;
        auto* d = (STORAGE_DEVICE_DESCRIPTOR*)b.data();
        std::string fab = d->VendorIdOffset && d->VendorIdOffset < n ? recortar((const char*)b.data() + d->VendorIdOffset) : "";
        std::string mod = d->ProductIdOffset && d->ProductIdOffset < n ? recortar((const char*)b.data() + d->ProductIdOffset) : "";
        modelo = fab.empty() || mod.rfind(fab, 0) == 0 ? mod : fab + " " + mod;
        bus = d->BusType == BusTypeNvme ? "NVMe" : d->BusType == BusTypeSata ? "SATA" : d->BusType == BusTypeUsb ? "USB" :
              d->BusType == BusTypeSd ? "SD" : d->BusType == BusTypeRAID ? "RAID" : "";
    }
    CloseHandle(h);
}

// La ficha del equipo. Necesita COM iniciado en el hilo (lo hace Hilo::bucle) por la batería de WinRT.
inline std::string ficha(const std::string& equipo) {
    const wchar_t* BIOS = L"HARDWARE\\DESCRIPTION\\System\\BIOS";
    const wchar_t* CPU = L"HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0";
    const wchar_t* NT = L"SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion";
    std::wstring windows = regTexto(NT, L"ProductName");
    std::wstring build = regTexto(NT, L"CurrentBuildNumber");
    // el registro sigue diciendo «Windows 10» en Windows 11: lo que manda es el número de compilación
    if (_wtoi(build.c_str()) >= 22000) {
        size_t k = windows.find(L"Windows 10");
        if (k != std::wstring::npos) windows.replace(k, 10, L"Windows 11");
    }
    DWORD ubr = regNumero(NT, L"UBR");
    int nucleos, p, e, hilos;
    nucleosHilos(nucleos, p, e, hilos);
    MEMORYSTATUSEX m{sizeof m};
    GlobalMemoryStatusEx(&m);
    ULONGLONG instaladaKb = 0;
    GetPhysicallyInstalledSystemMemory(&instaladaKb);
    std::string disco, bus;
    discoDeC(disco, bus);
    ULARGE_INTEGER libre{}, total{};
    GetDiskFreeSpaceExW(L"C:\\", &libre, &total, nullptr);
    double salud = NAN, diseno = NAN, llena = NAN;
    try {
        auto r = winrt::Windows::Devices::Power::Battery::AggregateBattery().GetReport();
        auto d = r.DesignCapacityInMilliwattHours();
        auto f = r.FullChargeCapacityInMilliwattHours();
        if (d && f && d.Value() > 0) { diseno = d.Value(); llena = f.Value(); salud = 100.0 * llena / diseno; }
    } catch (...) {}
    return "{\"t\":\"ficha\",\"equipo\":" + jsonTexto(equipo) +
           ",\"fabricante\":" + jsonTexto(u8(regTexto(BIOS, L"SystemManufacturer"))) +
           ",\"modelo\":" + jsonTexto(u8(regTexto(BIOS, L"SystemProductName"))) +
           ",\"cpu\":" + jsonTexto(u8(regTexto(CPU, L"ProcessorNameString"))) +
           ",\"nucleos\":" + std::to_string(nucleos) + ",\"p\":" + std::to_string(p) + ",\"e\":" + std::to_string(e) +
           ",\"hilos\":" + std::to_string(hilos) +
           ",\"ram\":" + std::to_string(m.ullTotalPhys) + ",\"ram_instalada\":" + std::to_string(instaladaKb * 1024) +
           ",\"gpus\":" + graficas() +
           ",\"windows\":" + jsonTexto(u8(windows)) + ",\"version\":" + jsonTexto(u8(regTexto(NT, L"DisplayVersion"))) +
           ",\"build\":" + jsonTexto(u8(build) + (ubr ? "." + std::to_string(ubr) : "")) +
           ",\"disco\":" + jsonTexto(disco) + ",\"bus\":" + jsonTexto(bus) +
           ",\"c_total\":" + std::to_string(total.QuadPart) +
           ",\"bat_salud\":" + num(salud) + ",\"bat_diseno\":" + num(diseno, 0) + ",\"bat_llena\":" + num(llena, 0) + "}";
}

// Bytes de red de las tarjetas físicas (Ethernet y WiFi; las de la VPN o Hyper-V no, para no contar dos veces).
inline void bytesRed(ULONG64& entra, ULONG64& sale, ULONG64& enlace) {
    entra = sale = enlace = 0;
    PMIB_IF_TABLE2 t = nullptr;
    if (GetIfTable2(&t) != NO_ERROR || !t) return;
    for (ULONG i = 0; i < t->NumEntries; i++) {
        const MIB_IF_ROW2& r = t->Table[i];
        if (!r.InterfaceAndOperStatusFlags.HardwareInterface || r.InterfaceAndOperStatusFlags.FilterInterface || r.OperStatus != IfOperStatusUp) continue;
        if (r.Type != IF_TYPE_ETHERNET_CSMACD && r.Type != IF_TYPE_IEEE80211) continue;
        entra += r.InOctets;
        sale += r.OutOctets;
        enlace = (std::max)(enlace, (ULONG64)r.ReceiveLinkSpeed);
    }
    FreeMibTable(t);
}

class Muestreador {
public:
    Muestreador() {
        if (PdhOpenQueryW(nullptr, 0, &q_) != ERROR_SUCCESS) { q_ = nullptr; return; }
        cpu_ = contador(L"\\Processor Information(_Total)\\% Processor Utility");
        perf_ = contador(L"\\Processor Information(_Total)\\% Processor Performance");
        frec_ = contador(L"\\Processor Information(_Total)\\Processor Frequency");
        nucleos_ = contador(L"\\Processor Information(*)\\% Processor Utility");
        gpu_ = contador(L"\\GPU Engine(*)\\Utilization Percentage");
        temps_ = contador(L"\\Thermal Zone Information(*)\\High Precision Temperature");
        vatios_ = contador(L"\\Energy Meter(*)\\Power");
        lee_ = contador(L"\\PhysicalDisk(_Total)\\Disk Read Bytes/sec");
        escribe_ = contador(L"\\PhysicalDisk(_Total)\\Disk Write Bytes/sec");
        inactivo_ = contador(L"\\PhysicalDisk(_Total)\\% Idle Time");
        procCpu_ = contador(L"\\Process(*)\\% Processor Time");
        procRam_ = contador(L"\\Process(*)\\Working Set - Private");
        nProc_ = contador(L"\\System\\Processes");
        nHilos_ = contador(L"\\System\\Threads");
        PdhCollectQueryData(q_);
        bytesRed(entra_, sale_, enlace_);
        t_ = GetTickCount64();
        hilos_ = (std::max)(1, (int)GetActiveProcessorCount(ALL_PROCESSOR_GROUPS));
    }
    ~Muestreador() { if (q_) PdhCloseQuery(q_); }
    Muestreador(const Muestreador&) = delete;
    Muestreador& operator=(const Muestreador&) = delete;

    std::string muestra() {
        if (q_) PdhCollectQueryData(q_);
        ULONGLONG ahora = GetTickCount64();
        double dt = (std::max)(0.2, (ahora - t_) / 1000.0);
        t_ = ahora;

        double cpu = uno(cpu_), ghz = uno(frec_) * uno(perf_) / 100.0 / 1000.0;

        // por núcleo: instancias «0,0», «0,1»... (grupo, número); fuera los totales
        std::vector<std::pair<int, double>> nuc;
        for (auto& x : lista(nucleos_)) {
            size_t coma = x.nombre.find(L',');
            if (coma == std::wstring::npos || x.nombre.find(L"_Total") != std::wstring::npos) continue;
            nuc.push_back({_wtoi(x.nombre.c_str()) * 1000 + _wtoi(x.nombre.c_str() + coma + 1), x.v});
        }
        std::sort(nuc.begin(), nuc.end());
        std::string sNuc = "[";
        for (size_t i = 0; i < nuc.size(); i++) sNuc += (i ? "," : "") + num((std::min)(100.0, nuc[i].second), 0);
        sNuc += "]";

        // GPU como el Administrador de tareas: cada motor suma lo de todos los procesos y manda el más ocupado
        std::map<std::wstring, double> motores;
        for (auto& x : lista(gpu_)) {
            size_t a = x.nombre.find(L"luid_"), z = x.nombre.find(L"_engtype_");
            if (a != std::wstring::npos && z != std::wstring::npos && z > a) motores[x.nombre.substr(a, z - a)] += x.v;
        }
        double gpu = motores.empty() ? NAN : 0;
        for (auto& kv : motores) gpu = (std::max)(gpu, kv.second);
        if (gpu > 100) gpu = 100;

        // zonas térmicas: décimas de kelvin
        std::string sTemps = "[";
        double tCpu = NAN, tMax = NAN;
        for (auto& x : lista(temps_)) {
            double c = x.v / 10.0 - 273.15;
            if (!(c > 0 && c < 130)) continue;
            std::wstring n = x.nombre;
            size_t pto = n.rfind(L'.');
            if (pto != std::wstring::npos) n = n.substr(pto + 1);   // «\_TZ.CPUZ» → «CPUZ»
            sTemps += (sTemps.size() > 1 ? "," : "") + std::string("{\"n\":") + jsonTexto(u8(n)) + ",\"c\":" + num(c) + "}";
            if (!std::isfinite(tMax) || c > tMax) tMax = c;
            std::wstring may = n;
            for (auto& ch : may) ch = towupper(ch);
            if (may.find(L"CPU") != std::wstring::npos) tCpu = c;
        }
        sTemps += "]";
        if (!std::isfinite(tCpu)) tCpu = tMax;

        // RAPL: «_pkg» es el paquete de la CPU entero; «psys», el sistema (no todos los portátiles lo dan)
        double wCpu = NAN, wSis = NAN;
        // (instancias en este portátil: «RAPL_Package0_PKG», «RAPL_Package0_Core0_CORE»..., en milivatios)
        for (auto& x : lista(vatios_)) {
            std::wstring n = x.nombre;
            for (auto& ch : n) ch = towupper(ch);
            if (n.find(L"_PKG") != std::wstring::npos) wCpu = x.v / 1000.0;
            else if (n.find(L"PSYS") != std::wstring::npos) wSis = x.v / 1000.0;
        }

        MEMORYSTATUSEX m{sizeof m};
        GlobalMemoryStatusEx(&m);

        ULONG64 entra, sale, enlace;
        bytesRed(entra, sale, enlace);
        double baja = entra >= entra_ ? (entra - entra_) / dt : 0, sube = sale >= sale_ ? (sale - sale_) / dt : 0;
        entra_ = entra; sale_ = sale;

        double inactivo = uno(inactivo_);
        double activo = std::isfinite(inactivo) ? (std::max)(0.0, (std::min)(100.0, 100.0 - inactivo)) : NAN;
        ULARGE_INTEGER libre{}, total{};
        GetDiskFreeSpaceExW(L"C:\\", &libre, &total, nullptr);

        SYSTEM_POWER_STATUS ps{};
        GetSystemPowerStatus(&ps);
        bool hayBateria = !(ps.BatteryFlag & 128) && ps.BatteryLifePercent <= 100;
        double batW = NAN;
        if (hayBateria) {
            try {
                auto r = winrt::Windows::Devices::Power::Battery::AggregateBattery().GetReport();
                auto c = r.ChargeRateInMilliwatts();
                if (c) batW = c.Value() / 1000.0;   // + cargando, − gastando
            } catch (...) {}
        }

        // procesos: juntos por nombre («chrome», «chrome#1»... = Chrome), los 6 que más CPU gastan
        std::map<std::wstring, std::pair<double, double>> procs;
        for (auto& x : lista(procCpu_)) if (x.nombre != L"_Total" && x.nombre != L"Idle") procs[base(x.nombre)].first += x.v / hilos_;
        for (auto& x : lista(procRam_)) if (x.nombre != L"_Total" && x.nombre != L"Idle") procs[base(x.nombre)].second += x.v;
        std::vector<std::pair<std::wstring, std::pair<double, double>>> top(procs.begin(), procs.end());
        std::sort(top.begin(), top.end(), [](auto& a, auto& b) {
            return a.second.first != b.second.first ? a.second.first > b.second.first : a.second.second > b.second.second;
        });
        std::string sTop = "[";
        for (size_t i = 0; i < top.size() && i < 6; i++)
            sTop += (i ? "," : "") + std::string("{\"n\":") + jsonTexto(u8(top[i].first)) + ",\"cpu\":" + num((std::min)(100.0, top[i].second.first)) +
                    ",\"ram\":" + num(top[i].second.second, 0) + "}";
        sTop += "]";

        return "{\"t\":\"monitor\",\"cpu\":" + num(std::isfinite(cpu) ? (std::min)(100.0, cpu) : cpu) + ",\"ghz\":" + num(ghz, 2) +
               ",\"nucleos\":" + sNuc + ",\"gpu\":" + num(gpu) +
               ",\"temp\":" + num(tCpu) + ",\"temps\":" + sTemps + ",\"w_cpu\":" + num(wCpu) + ",\"w_sis\":" + num(wSis) +
               ",\"ram\":" + std::to_string(m.ullTotalPhys - m.ullAvailPhys) + ",\"ram_total\":" + std::to_string(m.ullTotalPhys) +
               ",\"baja\":" + num(baja, 0) + ",\"sube\":" + num(sube, 0) + ",\"enlace\":" + std::to_string(enlace) +
               ",\"lee\":" + num(uno(lee_), 0) + ",\"escribe\":" + num(uno(escribe_), 0) + ",\"disco\":" + num(activo) +
               ",\"libre\":" + std::to_string(libre.QuadPart) + ",\"c_total\":" + std::to_string(total.QuadPart) +
               ",\"bat\":" + std::to_string(hayBateria ? (int)ps.BatteryLifePercent : -1) + ",\"ac\":" + (ps.ACLineStatus == 1 ? "true" : "false") +
               ",\"bat_w\":" + num(batW) +
               ",\"procesos\":" + num(uno(nProc_), 0) + ",\"hilos\":" + num(uno(nHilos_), 0) +
               ",\"encendido\":" + std::to_string(GetTickCount64() / 1000) + ",\"top\":" + sTop + "}";
    }

private:
    struct Valor { std::wstring nombre; double v; };

    PDH_HCOUNTER contador(const wchar_t* ruta) {
        PDH_HCOUNTER c = nullptr;
        return PdhAddEnglishCounterW(q_, ruta, 0, &c) == ERROR_SUCCESS ? c : nullptr;
    }
    static bool valido(DWORD s) { return s == PDH_CSTATUS_VALID_DATA || s == PDH_CSTATUS_NEW_DATA; }
    static double uno(PDH_HCOUNTER c) {
        PDH_FMT_COUNTERVALUE v{};
        if (!c || PdhGetFormattedCounterValue(c, PDH_FMT_DOUBLE | PDH_FMT_NOCAP100, nullptr, &v) != ERROR_SUCCESS || !valido(v.CStatus)) return NAN;
        return v.doubleValue;
    }
    static std::vector<Valor> lista(PDH_HCOUNTER c) {
        std::vector<Valor> r;
        if (!c) return r;
        DWORD bytes = 0, n = 0;
        if (PdhGetFormattedCounterArrayW(c, PDH_FMT_DOUBLE | PDH_FMT_NOCAP100, &bytes, &n, nullptr) != PDH_MORE_DATA || !bytes) return r;
        std::vector<uint8_t> b(bytes);
        auto* it = (PDH_FMT_COUNTERVALUE_ITEM_W*)b.data();
        if (PdhGetFormattedCounterArrayW(c, PDH_FMT_DOUBLE | PDH_FMT_NOCAP100, &bytes, &n, it) != ERROR_SUCCESS) return r;
        for (DWORD i = 0; i < n; i++)
            if (valido(it[i].FmtValue.CStatus) && it[i].szName) r.push_back({it[i].szName, it[i].FmtValue.doubleValue});
        return r;
    }
    static std::wstring base(const std::wstring& n) {
        size_t k = n.find(L'#');
        return k == std::wstring::npos ? n : n.substr(0, k);
    }

    PDH_HQUERY q_ = nullptr;
    PDH_HCOUNTER cpu_ = nullptr, perf_ = nullptr, frec_ = nullptr, nucleos_ = nullptr, gpu_ = nullptr, temps_ = nullptr, vatios_ = nullptr,
                 lee_ = nullptr, escribe_ = nullptr, inactivo_ = nullptr, procCpu_ = nullptr, procRam_ = nullptr, nProc_ = nullptr, nHilos_ = nullptr;
    ULONG64 entra_ = 0, sale_ = 0, enlace_ = 0;
    ULONGLONG t_ = 0;
    int hilos_ = 1;
};

// El hilo del monitor de una conexión: lo arranca «monitor empezar», lo para «monitor parar» o el fin del enlace.
// empezar() y parar() se llaman siempre desde el mismo hilo (el que atiende al móvil).
class Hilo {
public:
    ~Hilo() { parar(); }
    void empezar(const std::string& equipo, std::function<bool(const std::string&)> enviar) {
        if (h_.joinable()) {
            if (vivo_) return;   // ya está en marcha
            h_.join();           // se paró solo (el envío falló): se arranca de nuevo
        }
        parar_ = false;
        vivo_ = true;
        h_ = std::thread([this, equipo, enviar] { bucle(equipo, enviar); vivo_ = false; });
    }
    void parar() {
        parar_ = true;
        if (h_.joinable()) h_.join();
    }

private:
    void bucle(const std::string& equipo, const std::function<bool(const std::string&)>& enviar) {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (enviar(ficha(equipo))) {
            Muestreador m;
            ULONGLONG siguiente = GetTickCount64() + 1000;
            while (!parar_) {
                while (!parar_ && GetTickCount64() < siguiente) Sleep(50);
                if (parar_) break;
                siguiente += 1000;
                if (GetTickCount64() > siguiente) siguiente = GetTickCount64() + 1000;   // si se atrasó, no se acumula
                if (!enviar(m.muestra())) break;
            }
        }
        CoUninitialize();
    }
    std::thread h_;
    std::atomic<bool> parar_{false}, vivo_{false};
};

}  // namespace monitor
