#include "pch.h"
#include "SharedFrames.h"
#include <sddl.h>
#include <stdarg.h>

#pragma comment(lib, "advapi32")

void Note10Log(const wchar_t* format, ...)
{
	static const wchar_t* path = L"C:\\ProgramData\\Note10Cam\\camara.log";
	wchar_t msg[1024];
	va_list args;
	va_start(args, format);
	_vsnwprintf_s(msg, _countof(msg), _TRUNCATE, format, args);
	va_end(args);
	WINTRACE(L"Note10: %s", msg);

	SYSTEMTIME st;
	GetLocalTime(&st);
	wchar_t exe[MAX_PATH] = L"?";
	GetModuleFileNameW(nullptr, exe, _countof(exe));
	auto name = wcsrchr(exe, L'\\');
	char line[1600];
	char utf8[1200];
	WideCharToMultiByte(CP_UTF8, 0, msg, -1, utf8, sizeof(utf8), nullptr, nullptr);
	char exe8[MAX_PATH];
	WideCharToMultiByte(CP_UTF8, 0, name ? name + 1 : exe, -1, exe8, sizeof(exe8), nullptr, nullptr);
	auto len = sprintf_s(line, "%04u-%02u-%02u %02u:%02u:%02u.%03u [%u %s] %s\r\n",
		st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond, st.wMilliseconds,
		GetCurrentProcessId(), exe8, utf8);
	if (len <= 0)
		return;

	auto file = CreateFileW(path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
	if (file == INVALID_HANDLE_VALUE)
		return;
	LARGE_INTEGER size{};
	if (GetFileSizeEx(file, &size) && size.QuadPart > 2 * 1024 * 1024)
	{
		// keep it small: start again
		CloseHandle(file);
		file = CreateFileW(path, GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, TRUNCATE_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
		if (file == INVALID_HANDLE_VALUE)
			return;
	}
	DWORD written;
	WriteFile(file, line, (DWORD)len, &written, nullptr);
	CloseHandle(file);
}

uint32_t SharedFrames::FormatCode(REFGUID format)
{
	if (format == MFVideoFormat_NV12)
		return NOTE10_FORMAT_NV12;
	if (format == MFVideoFormat_RGB32)
		return NOTE10_FORMAT_RGB32;
	return 0;
}

SharedFrames::~SharedFrames()
{
	if (_view)
	{
		Header()->streaming = 0;
		UnmapViewOfFile(_view);
		_view = nullptr;
	}
	if (_map)
	{
		CloseHandle(_map);
		_map = nullptr;
	}
}

HRESULT SharedFrames::Ensure()
{
	if (_view)
		return S_OK;

	// Global section: System, LocalService, Administrators and authenticated users (the interactive user).
	PSECURITY_DESCRIPTOR sd = nullptr;
	SECURITY_ATTRIBUTES sa{ sizeof(sa), nullptr, FALSE };
	if (ConvertStringSecurityDescriptorToSecurityDescriptorW(
		L"D:P(A;;GA;;;SY)(A;;GA;;;LS)(A;;GA;;;BA)(A;;GA;;;AU)", SDDL_REVISION_1, &sd, nullptr))
	{
		sa.lpSecurityDescriptor = sd;
	}

	auto map = CreateFileMappingW(INVALID_HANDLE_VALUE, sa.lpSecurityDescriptor ? &sa : nullptr, PAGE_READWRITE, 0,
		NOTE10_TOTAL_SIZE, L"Global\\Note10Cam_v1");
	auto globalError = map ? ERROR_SUCCESS : GetLastError();
	auto global = map != nullptr;
	if (!map)
	{
		map = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, 0, NOTE10_TOTAL_SIZE, L"Local\\Note10Cam_v1");
	}
	if (sd)
		LocalFree(sd);
	if (!map)
	{
		auto error = GetLastError();
		Note10Log(L"SharedFrames: no section (Global error %u, Local error %u)", globalError, error);
		return HRESULT_FROM_WIN32(error);
	}

	auto view = (uint8_t*)MapViewOfFile(map, FILE_MAP_ALL_ACCESS, 0, 0, 0);
	if (!view)
	{
		auto error = GetLastError();
		CloseHandle(map);
		Note10Log(L"SharedFrames: MapViewOfFile error %u", error);
		return HRESULT_FROM_WIN32(error);
	}

	auto h = (Note10Header*)view;
	if (h->magic != NOTE10_MAGIC || h->version != NOTE10_VERSION)
	{
		ZeroMemory(h, NOTE10_HEADER_SIZE);
		h->version = NOTE10_VERSION;
		MemoryBarrier();
		h->magic = NOTE10_MAGIC;
	}
	_map = map;
	_global = global;
	_view = view;
	Note10Log(L"SharedFrames: section ready (%s%s)", global ? L"Global" : L"Local, Global error ", global ? L"" : std::to_wstring(globalError).c_str());
	return S_OK;
}

void SharedFrames::SetWanted(UINT width, UINT height, REFGUID format, UINT fps, bool streaming)
{
	if (!_view)
		return;
	auto h = Header();
	h->wantFps = fps;
	h->wantWidth = width;
	h->wantHeight = height;
	h->wantFormat = FormatCode(format);
	h->consumerTick = GetTickCount64();
	MemoryBarrier();
	h->streaming = streaming ? 1 : 0;
}

void SharedFrames::SetStreaming(bool streaming)
{
	if (!_view)
		return;
	Header()->consumerTick = GetTickCount64();
	Header()->streaming = streaming ? 1 : 0;
}

void SharedFrames::WaitForNewFrame(DWORD maxWaitMs)
{
	auto end = GetTickCount64() + maxWaitMs;
	while (GetTickCount64() < end)
	{
		if (_view)
		{
			auto h = Header();
			auto seq = h->frameSeq;
			if (seq != _lastSeq && !(seq & 1))
				return;
		}
		Sleep(2);
	}
}

void SharedFrames::FillBlack(BYTE* scan0, LONG pitch, uint32_t code, UINT width, UINT height)
{
	if (code == NOTE10_FORMAT_NV12)
	{
		for (UINT y = 0; y < height; y++)
			memset(scan0 + (LONG_PTR)pitch * y, 16, width);
		for (UINT y = 0; y < height / 2; y++)
			memset(scan0 + (LONG_PTR)pitch * (height + y), 128, width);
	}
	else
	{
		for (UINT y = 0; y < height; y++)
		{
			auto row = (uint32_t*)(scan0 + (LONG_PTR)pitch * y);
			for (UINT x = 0; x < width; x++)
				row[x] = 0xFF000000;
		}
	}
}

HRESULT SharedFrames::Fill(IMFSample* sample, REFGUID format, UINT width, UINT height)
{
	RETURN_HR_IF_NULL(E_POINTER, sample);
	auto code = FormatCode(format);
	RETURN_HR_IF(MF_E_INVALIDMEDIATYPE, !code || !width || !height);

	wil::com_ptr_nothrow<IMFMediaBuffer> buffer;
	RETURN_IF_FAILED(sample->GetBufferByIndex(0, &buffer));

	BYTE* scan0 = nullptr;
	LONG pitch = 0;
	BYTE* start = nullptr;
	DWORD length = 0;
	auto buffer2d = buffer.try_query<IMF2DBuffer2>();
	bool locked2d = false;
	if (buffer2d && SUCCEEDED(buffer2d->Lock2DSize(MF2DBuffer_LockFlags_Write, &scan0, &pitch, &start, &length)))
	{
		locked2d = true;
	}
	else
	{
		DWORD max = 0, cur = 0;
		RETURN_IF_FAILED(buffer->Lock(&scan0, &max, &cur));
		pitch = (LONG)(code == NOTE10_FORMAT_NV12 ? width : width * 4);
	}

	bool copied = false;
	if (_view)
	{
		auto h = Header();
		auto now = GetTickCount64();
		auto rowBytes = code == NOTE10_FORMAT_NV12 ? width : width * 4;
		auto rows = code == NOTE10_FORMAT_NV12 ? height + height / 2 : height;
		const BYTE* src = _view + NOTE10_HEADER_SIZE;
		for (int attempt = 0; attempt < 2; attempt++)
		{
			auto seq1 = h->frameSeq;
			MemoryBarrier();
			auto producerTick = h->producerTick;
			auto stride = (UINT)h->frameStride;
			if ((seq1 & 1) || !seq1 ||
				h->frameWidth != width || h->frameHeight != height || h->frameFormat != code ||
				producerTick > now + 1000 || now - producerTick > NOTE10_STALE_MS ||
				stride < rowBytes || (UINT64)stride * rows > NOTE10_DATA_SIZE)
			{
				break;
			}

			for (UINT y = 0; y < rows; y++)
				memcpy(scan0 + (LONG_PTR)pitch * y, src + (size_t)stride * y, rowBytes);
			MemoryBarrier();
			_lastSeq = seq1;
			copied = true;
			// if the producer started a new frame meanwhile, the copy may be torn: try once more
			// (a torn copy is still better than black)
			if (h->frameSeq == seq1)
				break;
		}
		h->consumerTick = now;
		h->consumerFrames = h->consumerFrames + 1;
	}
	if (!copied)
	{
		FillBlack(scan0, pitch, code, width, height);
		// mark the frame that is there (old, of another size...) as seen: otherwise WaitForNewFrame
		// returns at once and the application gets black frames without pacing (hundreds per second)
		if (_view)
		{
			auto seq = Header()->frameSeq;
			if (!(seq & 1))
				_lastSeq = seq;
		}
	}

	if (locked2d)
	{
		buffer2d->Unlock2D();
	}
	else
	{
		buffer->Unlock();
		buffer->SetCurrentLength(code == NOTE10_FORMAT_NV12 ? width * height * 3 / 2 : width * height * 4);
	}

	_delivered++;
	if (copied)
		_real++;
	if (_delivered == 1 || _delivered == 300 || (_delivered % 9000) == 0)
	{
		Note10Log(L"Fill: %llu samples delivered, %llu with phone image (%ux%u %s, 2D lock %d, pitch %d)",
			_delivered, _real, width, height, code == NOTE10_FORMAT_NV12 ? L"NV12" : L"RGB32", locked2d ? 1 : 0, pitch);
	}
	return S_OK;
}
