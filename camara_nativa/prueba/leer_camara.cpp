// Abre una cámara de Windows por su nombre como cualquier aplicación (Media Foundation, a través del
// servicio de cámaras) y lee cuadros. Sirve para comprobar la cámara «Note 10+» ya instalada.
//
//   leer_camara.exe "<parte del nombre>" <ancho> <alto> <nv12|rgb32> <cuadros> <salida.raw> [fps]
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <mferror.h>
#include <stdio.h>
#include <string>
#include <vector>
#include <set>

#pragma comment(lib, "mfplat")
#pragma comment(lib, "mf")
#pragma comment(lib, "mfreadwrite")
#pragma comment(lib, "mfuuid")
#pragma comment(lib, "ole32")

#define CHECK(x) do { HRESULT _hr = (x); if (FAILED(_hr)) { printf("FALLO %s -> 0x%08X (linea %d)\n", #x, (unsigned)_hr, __LINE__); fflush(stdout); return 1; } } while (0)

int wmain(int argc, wchar_t** argv)
{
	if (argc < 7) { printf("uso: leer_camara.exe <nombre> <ancho> <alto> <nv12|rgb32> <cuadros> <salida.raw>\n"); return 2; }
	UINT w = _wtoi(argv[2]), h = _wtoi(argv[3]);
	bool nv12 = !_wcsicmp(argv[4], L"nv12");
	int frames = _wtoi(argv[5]);
	UINT fps = argc > 7 ? _wtoi(argv[7]) : 30;  // opcional: fps del tipo (30 o 60)
	CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
	CHECK(MFStartup(MF_VERSION));

	IMFAttributes* attrs = nullptr;
	CHECK(MFCreateAttributes(&attrs, 1));
	CHECK(attrs->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID));
	IMFActivate** devices = nullptr;
	UINT32 count = 0;
	CHECK(MFEnumDeviceSources(attrs, &devices, &count));
	IMFActivate* chosen = nullptr;
	for (UINT32 i = 0; i < count; i++)
	{
		WCHAR* name = nullptr;
		UINT32 len = 0;
		devices[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, &name, &len);
		if (!chosen && name && wcsstr(name, argv[1])) { chosen = devices[i]; wprintf(L"Abriendo: %s\n", name); }
		CoTaskMemFree(name);
	}
	if (!chosen) { printf("FALLO no encuentro la camara\n"); return 1; }

	IMFMediaSource* source = nullptr;
	auto t0 = GetTickCount64();
	CHECK(chosen->ActivateObject(IID_PPV_ARGS(&source)));
	IMFAttributes* rattrs = nullptr;
	CHECK(MFCreateAttributes(&rattrs, 1));
	IMFSourceReader* reader = nullptr;
	CHECK(MFCreateSourceReaderFromMediaSource(source, rattrs, &reader));

	// lista de tipos y elección
	bool found = false;
	printf("Tipos:");
	for (DWORD i = 0;; i++)
	{
		IMFMediaType* t = nullptr;
		if (FAILED(reader->GetNativeMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, i, &t))) break;
		GUID sub{};
		UINT32 tw = 0, th = 0, num = 0, den = 0;
		t->GetGUID(MF_MT_SUBTYPE, &sub);
		MFGetAttributeSize(t, MF_MT_FRAME_SIZE, &tw, &th);
		MFGetAttributeRatio(t, MF_MT_FRAME_RATE, &num, &den);
		bool isNv12 = sub == MFVideoFormat_NV12;
		printf(" %ux%u %s %u/%u;", tw, th, isNv12 ? "NV12" : sub == MFVideoFormat_RGB32 ? "RGB32" : "?", num, den);
		if (!found && tw == w && th == h && isNv12 == nv12 && den && num / den == fps)
		{
			CHECK(reader->SetCurrentMediaType(MF_SOURCE_READER_FIRST_VIDEO_STREAM, nullptr, t));
			found = true;
		}
		t->Release();
	}
	printf("\n");
	if (!found) { printf("FALLO tipo no disponible\n"); return 1; }

	int real = 0, black = 0, total = 0;
	std::set<unsigned> ids;
	std::vector<BYTE> last;
	ULONGLONG firstFrame = 0, tStart = 0;
	LONGLONG firstTs = -1, lastTs = 0;
	ULONGLONG prevTick = 0, maxGap = 0;
	int gaps = 0;  // huecos de más de 1,5 veces lo que dura un cuadro
	for (int n = 0; n < frames; n++)
	{
		DWORD stream = 0, flags = 0;
		LONGLONG ts = 0;
		IMFSample* sample = nullptr;
		CHECK(reader->ReadSample(MF_SOURCE_READER_FIRST_VIDEO_STREAM, 0, &stream, &flags, &ts, &sample));
		if (!sample) { n--; continue; }
		if (!firstFrame) { firstFrame = GetTickCount64() - t0; tStart = GetTickCount64(); }
		auto nowTick = GetTickCount64();
		if (prevTick && n > 30)  // tras el arranque
		{
			auto gap = nowTick - prevTick;
			if (gap > maxGap) maxGap = gap;
			if (gap * fps > 1500) gaps++;
		}
		prevTick = nowTick;
		if (firstTs < 0) firstTs = ts;
		lastTs = ts;
		IMFMediaBuffer* buffer = nullptr;
		CHECK(sample->ConvertToContiguousBuffer(&buffer));
		BYTE* data = nullptr;
		DWORD max = 0, cur = 0;
		CHECK(buffer->Lock(&data, &max, &cur));
		bool isBlack = true;
		for (UINT k = 0; k < 64 && isBlack; k++)
		{
			UINT x = (k * 97) % w, y = (k * 53) % h;
			if (nv12) isBlack = data[y * w + x] == 16;
			else isBlack = (data[(y * w + x) * 4] | data[(y * w + x) * 4 + 1] | data[(y * w + x) * 4 + 2]) == 0;
		}
		unsigned id = nv12 ? (data[0] | (data[1] << 8) | (data[2] << 16) | (data[3] << 24))
			: (data[0] | (data[4] << 8) | (data[8] << 16) | (data[12] << 24));
		total++;
		if (isBlack) black++; else { real++; ids.insert(id); }
		if (n == frames - 1) last.assign(data, data + cur);
		buffer->Unlock();
		buffer->Release();
		sample->Release();
	}
	double secs = (GetTickCount64() - tStart) / 1000.0;
	printf("Primer cuadro a los %llu ms. %d cuadros en %.2f s (%.1f fps), %d con imagen, %d negros, %zu distintos; marcas de tiempo %.2f s; hueco max %llu ms, %d huecos largos\n",
		firstFrame, total, secs, secs > 0 ? (total - 1) / secs : 0, real, black, ids.size(), (lastTs - firstTs) / 1e7, maxGap, gaps);
	FILE* f = nullptr;
	if (!_wfopen_s(&f, argv[6], L"wb") && f) { fwrite(last.data(), 1, last.size(), f); fclose(f); }
	reader->Release();
	source->Shutdown();
	source->Release();
	printf("OK\n");
	return 0;
}
