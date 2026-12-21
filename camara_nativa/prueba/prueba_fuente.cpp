// Prueba de la fuente de vídeo «Note 10+» sin instalar nada: carga la DLL en este proceso,
// arranca la fuente como lo haría el servicio de cámaras de Windows y pide cuadros.
//
//   prueba_fuente.exe <dll> <ancho> <alto> <nv12|rgb32> <cuadros> <salida.raw>
//
// Imprime los tipos que ofrece, cuántos cuadros llegan con imagen del emisor (no negros),
// los cuadros por segundo y prueba parar y reanudar con SetStreamState. Guarda el último cuadro.
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mferror.h>
#include <stdio.h>
#include <string>
#include <vector>
#include <set>

#pragma comment(lib, "mfplat")
#pragma comment(lib, "mf")
#pragma comment(lib, "mfuuid")
#pragma comment(lib, "ole32")

static const GUID CLSID_Note10 = { 0xf6829a69,0x579b,0x40ec,{0x81,0x1c,0x8e,0x07,0x12,0xf7,0x8d,0xfe} };

#define CHECK(x) do { HRESULT _hr = (x); if (FAILED(_hr)) { printf("FALLO %s -> 0x%08X (linea %d)\n", #x, (unsigned)_hr, __LINE__); fflush(stdout); return 1; } } while (0)

template <class T> struct Ptr
{
	T* p = nullptr;
	~Ptr() { if (p) p->Release(); }
	T** operator&() { return &p; }
	T* operator->() { return p; }
	operator T* () { return p; }
};

static const char* Name(REFGUID g) { return g == MFVideoFormat_NV12 ? "NV12" : g == MFVideoFormat_RGB32 ? "RGB32" : "?"; }

struct Result { int total = 0; int black = 0; int real = 0; std::set<unsigned> ids; double seconds = 0; };

// Reads one MEMediaSample from the stream (skipping other events).
static HRESULT NextSample(IMFMediaStream* stream, IMFSample** sample)
{
	for (int i = 0; i < 20; i++)
	{
		Ptr<IMFMediaEvent> e;
		HRESULT hr = stream->GetEvent(0, &e);
		if (FAILED(hr)) return hr;
		MediaEventType met;
		e->GetType(&met);
		HRESULT status = S_OK;
		e->GetStatus(&status);
		if (FAILED(status)) return status;
		if (met == MEMediaSample)
		{
			PROPVARIANT v;
			PropVariantInit(&v);
			e->GetValue(&v);
			hr = v.punkVal->QueryInterface(IID_PPV_ARGS(sample));
			PropVariantClear(&v);
			return hr;
		}
	}
	return E_FAIL;
}

static int Pull(IMFMediaStream* stream, int frames, UINT w, UINT h, bool nv12, Result& r, std::vector<BYTE>* last)
{
	auto t0 = GetTickCount64();
	for (int n = 0; n < frames; n++)
	{
		CHECK(stream->RequestSample(nullptr));
		Ptr<IMFSample> sample;
		CHECK(NextSample(stream, &sample));
		Ptr<IMFMediaBuffer> buffer;
		CHECK(sample->ConvertToContiguousBuffer(&buffer));
		BYTE* data = nullptr;
		DWORD max = 0, cur = 0;
		CHECK(buffer->Lock(&data, &max, &cur));
		DWORD expected = nv12 ? w * h * 3 / 2 : w * h * 4;
		if (cur < expected)
		{
			printf("Cuadro %d: longitud %u, esperaba %u\n", n, cur, expected);
		}
		// black? NV12: Y=16 at a few points; RGB32: B=G=R=0
		bool black = true;
		for (UINT k = 0; k < 64 && black; k++)
		{
			UINT x = (k * 97) % w, y = (k * 53) % h;
			if (nv12) black = data[y * w + x] == 16;
			else black = (data[(y * w + x) * 4] | data[(y * w + x) * 4 + 1] | data[(y * w + x) * 4 + 2]) == 0;
		}
		// frame id written by the test sender in the first 4 pixels (Y plane / blue channel)
		unsigned id = nv12 ? (data[0] | (data[1] << 8) | (data[2] << 16) | (data[3] << 24))
			: (data[0] | (data[4] << 8) | (data[8] << 16) | (data[12] << 24));
		r.total++;
		if (black) r.black++; else { r.real++; r.ids.insert(id); }
		if (last && n == frames - 1)
			last->assign(data, data + expected);
		buffer->Unlock();
	}
	r.seconds = (GetTickCount64() - t0) / 1000.0;
	return 0;
}

static void Report(const char* title, const Result& r)
{
	printf("%s: %d cuadros en %.2f s (%.1f fps), %d con imagen, %d negros, %zu distintos\n",
		title, r.total, r.seconds, r.seconds > 0 ? r.total / r.seconds : 0, r.real, r.black, r.ids.size());
	fflush(stdout);
}

int wmain(int argc, wchar_t** argv)
{
	if (argc < 7)
	{
		printf("uso: prueba_fuente.exe <dll> <ancho> <alto> <nv12|rgb32> <cuadros> <salida.raw>\n");
		return 2;
	}
	UINT w = _wtoi(argv[2]), h = _wtoi(argv[3]);
	bool nv12 = !_wcsicmp(argv[4], L"nv12");
	int frames = _wtoi(argv[5]);
	UINT fps = argc > 7 ? _wtoi(argv[7]) : 30;  // opcional: fps del tipo (30 o 60)

	CHECK(CoInitializeEx(nullptr, COINIT_MULTITHREADED));
	CHECK(MFStartup(MF_VERSION));

	HMODULE dll = LoadLibraryW(argv[1]);
	if (!dll) { printf("FALLO LoadLibrary %u\n", GetLastError()); return 1; }
	auto getClass = (HRESULT(WINAPI*)(REFCLSID, REFIID, void**))GetProcAddress(dll, "DllGetClassObject");
	if (!getClass) { printf("FALLO sin DllGetClassObject\n"); return 1; }

	Ptr<IClassFactory> factory;
	CHECK(getClass(CLSID_Note10, IID_IClassFactory, (void**)&factory));
	Ptr<IMFActivate> activate;
	CHECK(factory->CreateInstance(nullptr, IID_IMFActivate, (void**)&activate));
	Ptr<IMFMediaSource> source;
	CHECK(activate->ActivateObject(IID_IMFMediaSource, (void**)&source));

	Ptr<IMFPresentationDescriptor> pd;
	CHECK(source->CreatePresentationDescriptor(&pd));
	BOOL selected = FALSE;
	Ptr<IMFStreamDescriptor> sd;
	CHECK(pd->GetStreamDescriptorByIndex(0, &selected, &sd));
	DWORD streamId = 0;
	CHECK(sd->GetStreamIdentifier(&streamId));
	Ptr<IMFMediaTypeHandler> handler;
	CHECK(sd->GetMediaTypeHandler(&handler));
	DWORD typeCount = 0;
	CHECK(handler->GetMediaTypeCount(&typeCount));
	IMFMediaType* chosen = nullptr;
	printf("Tipos ofrecidos:");
	for (DWORD i = 0; i < typeCount; i++)
	{
		IMFMediaType* t = nullptr;
		CHECK(handler->GetMediaTypeByIndex(i, &t));
		GUID sub{};
		UINT32 tw = 0, th = 0, num = 0, den = 0, stride = 0;
		t->GetGUID(MF_MT_SUBTYPE, &sub);
		MFGetAttributeSize(t, MF_MT_FRAME_SIZE, &tw, &th);
		MFGetAttributeRatio(t, MF_MT_FRAME_RATE, &num, &den);
		t->GetUINT32(MF_MT_DEFAULT_STRIDE, &stride);
		printf(" [%u] %ux%u %s %u/%u stride %u;", i, tw, th, Name(sub), num, den, stride);
		if (!chosen && tw == w && th == h && (sub == MFVideoFormat_NV12) == nv12 && den && num / den == fps)
			chosen = t;
		else
			t->Release();
	}
	printf("\n");
	if (!chosen) { printf("FALLO no hay tipo %ux%u %s\n", w, h, nv12 ? "NV12" : "RGB32"); return 1; }
	CHECK(handler->SetCurrentMediaType(chosen));
	chosen->Release();
	CHECK(pd->SelectStream(0));

	Ptr<IMFSampleAllocatorControl> control;
	CHECK(source->QueryInterface(IID_PPV_ARGS(&control)));
	Ptr<IMFVideoSampleAllocatorEx> allocator;
	CHECK(MFCreateVideoSampleAllocatorEx(IID_PPV_ARGS(&allocator)));
	CHECK(control->SetDefaultAllocator(streamId, allocator));

	PROPVARIANT start;
	PropVariantInit(&start);
	CHECK(source->Start(pd, nullptr, &start));

	Ptr<IMFMediaStream> stream;
	for (int i = 0; i < 10 && !stream.p; i++)
	{
		Ptr<IMFMediaEvent> e;
		CHECK(source->GetEvent(0, &e));
		MediaEventType met;
		e->GetType(&met);
		if (met == MENewStream || met == MEUpdatedStream)
		{
			PROPVARIANT v;
			PropVariantInit(&v);
			e->GetValue(&v);
			CHECK(v.punkVal->QueryInterface(IID_PPV_ARGS(&stream)));
			PropVariantClear(&v);
		}
	}
	if (!stream.p) { printf("FALLO no llego MENewStream\n"); return 1; }

	std::vector<BYTE> last;
	Result first;
	if (Pull(stream, frames, w, h, nv12, first, &last)) return 1;
	Report("Tanda 1", first);

	// stop and resume through IMFMediaStream2 (what Frame Server does when a client pauses/stops)
	Ptr<IMFMediaStream2> stream2;
	CHECK(stream->QueryInterface(IID_PPV_ARGS(&stream2)));
	CHECK(stream2->SetStreamState(MF_STREAM_STATE_STOPPED));
	CHECK(stream2->SetStreamState(MF_STREAM_STATE_RUNNING));
	Result second;
	if (Pull(stream, 30, w, h, nv12, second, nullptr)) return 1;
	Report("Tras parar y reanudar", second);
	CHECK(stream2->SetStreamState(MF_STREAM_STATE_PAUSED));
	CHECK(stream2->SetStreamState(MF_STREAM_STATE_RUNNING));
	Result third;
	if (Pull(stream, 15, w, h, nv12, third, nullptr)) return 1;
	Report("Tras pausa", third);

	FILE* f = nullptr;
	if (!_wfopen_s(&f, argv[6], L"wb") && f)
	{
		fwrite(last.data(), 1, last.size(), f);
		fclose(f);
	}

	CHECK(source->Stop());
	CHECK(source->Shutdown());
	activate->ShutdownObject();
	printf("OK\n");
	return 0;
}
