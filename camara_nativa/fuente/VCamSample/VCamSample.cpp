// Note 10+: control of the Windows 11 virtual camera (no window).
//
//   note10cam.exe sesion [--padre PID]  camera present while this process runs (like plugging a USB webcam);
//                                       ends when Local\Note10Cam_Salir is signaled or the parent process exits
//   note10cam.exe crear                 permanent camera (System lifetime) for the current user
//   note10cam.exe quitar                removes the camera (both lifetimes)
//   note10cam.exe estado                lists the Media Foundation video cameras that Windows sees
//
// Exit code 0 = OK, otherwise the HRESULT. Messages go to stdout (if any) and to the parent console.
#include "framework.h"
#include "tools.h"

#include <shellapi.h>
#pragma comment(lib, "shell32")
#pragma comment(lib, "mfplat")
#pragma comment(lib, "mf")
#pragma comment(lib, "mfuuid")

// Note 10+ media source: f6829a69-579b-40ec-811c-8e0712f78dfe
static GUID CLSID_VCam = { 0xf6829a69,0x579b,0x40ec,{0x81,0x1c,0x8e,0x07,0x12,0xf7,0x8d,0xfe} };
static const wchar_t* CameraName = L"Note 10+";

static HANDLE _out = INVALID_HANDLE_VALUE;

static void Print(const wchar_t* format, ...)
{
	wchar_t msg[2048];
	va_list args;
	va_start(args, format);
	_vsnwprintf_s(msg, _countof(msg), _TRUNCATE, format, args);
	va_end(args);
	WINTRACE(L"note10cam: %s", msg);
	if (_out == INVALID_HANDLE_VALUE || !_out)
		return;

	char utf8[4096];
	auto len = WideCharToMultiByte(CP_UTF8, 0, msg, -1, utf8, sizeof(utf8) - 2, nullptr, nullptr);
	if (len <= 0)
		return;
	len--; // terminating zero
	utf8[len++] = '\r';
	utf8[len++] = '\n';
	DWORD written;
	WriteFile(_out, utf8, len, &written, nullptr);
}

static HRESULT CreateCamera(MFVirtualCameraLifetime lifetime, IMFVirtualCamera** camera)
{
	auto clsid = GUID_ToStringW(CLSID_VCam);
	return MFCreateVirtualCamera(
		MFVirtualCameraType_SoftwareCameraSource,
		lifetime,
		MFVirtualCameraAccess_CurrentUser,
		CameraName,
		clsid.c_str(),
		nullptr,
		0,
		camera);
}

static HRESULT Session(DWORD parentPid)
{
	wil::unique_handle mutex(CreateMutexW(nullptr, TRUE, L"Local\\Note10Cam_Sesion"));
	if (mutex && GetLastError() == ERROR_ALREADY_EXISTS)
	{
		Print(L"Ya hay otra sesion de la camara abierta");
		return HRESULT_FROM_WIN32(ERROR_ALREADY_EXISTS);
	}

	wil::unique_handle quit(CreateEventW(nullptr, TRUE, FALSE, L"Local\\Note10Cam_Salir"));
	RETURN_LAST_ERROR_IF_NULL(quit);
	ResetEvent(quit.get());

	wil::unique_handle parent;
	if (parentPid)
	{
		parent.reset(OpenProcess(SYNCHRONIZE, FALSE, parentPid));
		if (!parent)
		{
			Print(L"No encuentro el proceso padre %u", parentPid);
			return HRESULT_FROM_WIN32(ERROR_NOT_FOUND);
		}
	}

	wil::com_ptr_nothrow<IMFVirtualCamera> camera;
	auto hr = CreateCamera(MFVirtualCameraLifetime_Session, &camera);
	if (FAILED(hr))
	{
		Print(L"MFCreateVirtualCamera fallo: 0x%08X", hr);
		return hr;
	}
	hr = camera->Start(nullptr);
	if (FAILED(hr))
	{
		Print(L"Start fallo: 0x%08X", hr);
		return hr;
	}
	Print(L"OK camara presente");

	HANDLE handles[2] = { quit.get(), parent.get() };
	auto count = parent ? 2 : 1;
	auto wait = WaitForMultipleObjects(count, handles, FALSE, INFINITE);
	Print(L"Fin de la sesion (%s)", wait == WAIT_OBJECT_0 ? L"aviso de salida" : L"el padre termino");

	// like the original sample: Remove (not Shutdown) so the camera disappears cleanly
	hr = camera->Remove();
	Print(L"Remove: 0x%08X", hr);
	camera.reset();
	return S_OK;
}

static HRESULT Create()
{
	wil::com_ptr_nothrow<IMFVirtualCamera> camera;
	auto hr = CreateCamera(MFVirtualCameraLifetime_System, &camera);
	if (FAILED(hr))
	{
		Print(L"MFCreateVirtualCamera fallo: 0x%08X", hr);
		return hr;
	}
	hr = camera->Start(nullptr);
	Print(hr == S_OK ? L"OK camara permanente creada" : L"Start fallo: 0x%08X", hr);
	return hr;
}

static HRESULT RemoveAll()
{
	HRESULT result = S_OK;
	MFVirtualCameraLifetime lifetimes[] = { MFVirtualCameraLifetime_Session, MFVirtualCameraLifetime_System };
	for (auto lifetime : lifetimes)
	{
		wil::com_ptr_nothrow<IMFVirtualCamera> camera;
		auto hr = CreateCamera(lifetime, &camera);
		if (SUCCEEDED(hr))
		{
			hr = camera->Remove();
		}
		Print(L"Quitar (%s): 0x%08X", lifetime == MFVirtualCameraLifetime_System ? L"permanente" : L"sesion", hr);
	}
	return result;
}

static HRESULT List()
{
	wil::com_ptr_nothrow<IMFAttributes> attributes;
	RETURN_IF_FAILED(MFCreateAttributes(&attributes, 1));
	RETURN_IF_FAILED(attributes->SetGUID(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID));
	IMFActivate** devices = nullptr;
	UINT32 count = 0;
	RETURN_IF_FAILED(MFEnumDeviceSources(attributes.get(), &devices, &count));
	Print(L"Camaras: %u", count);
	for (UINT32 i = 0; i < count; i++)
	{
		wil::unique_cotaskmem_string name;
		wil::unique_cotaskmem_string link;
		UINT32 len = 0;
		devices[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_FRIENDLY_NAME, &name, &len);
		devices[i]->GetAllocatedString(MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_SYMBOLIC_LINK, &link, &len);
		Print(L"  %s | %s", name ? name.get() : L"?", link ? link.get() : L"?");
		devices[i]->Release();
	}
	CoTaskMemFree(devices);
	return S_OK;
}

int APIENTRY wWinMain(_In_ HINSTANCE hInstance, _In_opt_ HINSTANCE hPrevInstance, _In_ LPWSTR lpCmdLine, _In_ int nCmdShow)
{
	UNREFERENCED_PARAMETER(hInstance);
	UNREFERENCED_PARAMETER(hPrevInstance);
	UNREFERENCED_PARAMETER(lpCmdLine);
	UNREFERENCED_PARAMETER(nCmdShow);

	WinTraceRegister();
	_out = GetStdHandle(STD_OUTPUT_HANDLE);
	if (!_out || _out == INVALID_HANDLE_VALUE)
	{
		if (AttachConsole(ATTACH_PARENT_PROCESS))
		{
			_out = CreateFileW(L"CONOUT$", GENERIC_WRITE, FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, 0, nullptr);
		}
	}

	int argc = 0;
	auto argv = CommandLineToArgvW(GetCommandLineW(), &argc);
	std::wstring mode = argc > 1 ? argv[1] : L"";
	DWORD parentPid = 0;
	for (int i = 2; i + 1 < argc; i++)
	{
		if (!wcscmp(argv[i], L"--padre"))
		{
			parentPid = wcstoul(argv[i + 1], nullptr, 10);
		}
	}
	LocalFree(argv);

	winrt::init_apartment();
	auto hr = MFStartup(MF_VERSION);
	if (FAILED(hr))
	{
		Print(L"MFStartup fallo: 0x%08X", hr);
		return hr;
	}

	if (mode == L"sesion")
	{
		hr = Session(parentPid);
	}
	else if (mode == L"crear")
	{
		hr = Create();
	}
	else if (mode == L"quitar")
	{
		hr = RemoveAll();
	}
	else if (mode == L"estado")
	{
		hr = List();
	}
	else
	{
		Print(L"Uso: note10cam.exe sesion [--padre PID] | crear | quitar | estado");
		hr = E_INVALIDARG;
	}

	MFShutdown();
	WinTraceUnregister();
	return hr;
}
