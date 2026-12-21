#include "pch.h"
#include "Undocumented.h"
#include "Tools.h"
#include "EnumNames.h"
#include "MFTools.h"
#include "SharedFrames.h"
#include "MediaStream.h"
#include "MediaSource.h"

// 9-12-2026: 4K is offered only if C:\ProgramData\Note10Cam\ajustes.txt says 4k=1 (the laptop bridge writes it
// from the switch in the phone app). Read each time Windows creates the source (when an app opens the camera and
// no other app has it). No file or unreadable = no 4K: at 4K the phone heats up and slows down after ~13 min.
static bool Offer4K()
{
	auto file = CreateFileW(L"C:\\ProgramData\\Note10Cam\\ajustes.txt", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
		nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
	if (file == INVALID_HANDLE_VALUE)
		return false;
	char buffer[256] = {};
	DWORD read = 0;
	auto ok = ReadFile(file, buffer, sizeof(buffer) - 1, &read, nullptr);
	CloseHandle(file);
	return ok && strstr(buffer, "4k=1") != nullptr;
}

HRESULT MediaStream::Initialize(IMFMediaSource* source, int index)
{
	RETURN_HR_IF_NULL(E_POINTER, source);
	_source = source;
	_index = index;

	RETURN_IF_FAILED(SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, PINNAME_VIDEO_CAPTURE));
	RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_STREAM_ID, index));
	RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1));
	RETURN_IF_FAILED(SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes::MFFrameSourceTypes_Color));

	RETURN_IF_FAILED(MFCreateEventQueue(&_queue));

	// Note 10+: the phone camera gives up to 4K30. NV12 first (what most apps prefer), 16:9 sizes.
	// 60 fps types at the end (the phone's high-speed mode: 1080p front, 720p rear), so the default stays 1080p30.
	// (Checked 7-12-2026: above 4K the phone's encoders fail, H.264 and HEVC, so no 12/16 MP types.)
	struct VideoMode { UINT width; UINT height; const GUID* subtype; UINT fps; };
	static const VideoMode modes[] =
	{
		{ 1920, 1080, &MFVideoFormat_NV12, 30 },
		{ 3840, 2160, &MFVideoFormat_NV12, 30 },
		{ 1280, 720, &MFVideoFormat_NV12, 30 },
		{ 1920, 1080, &MFVideoFormat_RGB32, 30 },
		{ 1280, 720, &MFVideoFormat_RGB32, 30 },
		{ 1920, 1080, &MFVideoFormat_NV12, 60 },
		{ 1280, 720, &MFVideoFormat_NV12, 60 },
	};
	auto with4K = Offer4K();
	VideoMode offered[_countof(modes)];
	size_t count = 0;
	for (auto& mode : modes)
	{
		if (with4K || mode.width <= 1920)
			offered[count++] = mode;
	}
	Note10Log(L"Source types: %u (4K %s)", (UINT)count, with4K ? L"on" : L"off");
	auto types = wil::make_unique_cotaskmem_array<wil::com_ptr_nothrow<IMFMediaType>>(count);
	for (size_t i = 0; i < count; i++)
	{
		auto& mode = offered[i];
		auto nv12 = *mode.subtype == MFVideoFormat_NV12;
		wil::com_ptr_nothrow<IMFMediaType> type;
		RETURN_IF_FAILED(MFCreateMediaType(&type));
		RETURN_IF_FAILED(type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video));
		RETURN_IF_FAILED(type->SetGUID(MF_MT_SUBTYPE, *mode.subtype));
		RETURN_IF_FAILED(MFSetAttributeSize(type.get(), MF_MT_FRAME_SIZE, mode.width, mode.height));
		// NV12: stride of the Y plane = width; RGB32: positive stride = top-down rows
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_DEFAULT_STRIDE, nv12 ? mode.width : mode.width * 4));
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive));
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE));
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE));
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_SAMPLE_SIZE, nv12 ? mode.width * mode.height * 3 / 2 : mode.width * mode.height * 4));
		RETURN_IF_FAILED(MFSetAttributeRatio(type.get(), MF_MT_FRAME_RATE, mode.fps, 1));
		RETURN_IF_FAILED(MFSetAttributeRatio(type.get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1));
		auto bitrate = (uint32_t)((UINT64)mode.width * mode.height * (nv12 ? 12 : 32) * mode.fps);
		RETURN_IF_FAILED(type->SetUINT32(MF_MT_AVG_BITRATE, bitrate));
		types[i] = type.detach();
	}

	RETURN_IF_FAILED_MSG(MFCreateStreamDescriptor(_index, (DWORD)types.size(), types.get(), &_descriptor), "MFCreateStreamDescriptor failed");

	wil::com_ptr_nothrow<IMFMediaTypeHandler> handler;
	RETURN_IF_FAILED(_descriptor->GetMediaTypeHandler(&handler));
	TraceMFAttributes(handler.get(), L"MediaTypeHandler");
	RETURN_IF_FAILED(handler->SetCurrentMediaType(types[0]));

	return S_OK;
}

HRESULT MediaStream::Start(IMFMediaType* type, bool queueEvent)
{
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue || !_allocator || !_descriptor);

	// SetStreamState(RUNNING) after a stop comes without a type: use the current one
	wil::com_ptr_nothrow<IMFMediaType> current;
	if (!type)
	{
		wil::com_ptr_nothrow<IMFMediaTypeHandler> handler;
		RETURN_IF_FAILED(_descriptor->GetMediaTypeHandler(&handler));
		RETURN_IF_FAILED(handler->GetCurrentMediaType(&current));
		type = current.get();
	}

	RETURN_IF_FAILED(type->GetGUID(MF_MT_SUBTYPE, &_format));
	RETURN_IF_FAILED(MFGetAttributeSize(type, MF_MT_FRAME_SIZE, &_width, &_height));
	UINT32 num = 30, den = 1;
	MFGetAttributeRatio(type, MF_MT_FRAME_RATE, &num, &den);
	_fps = den ? (num + den / 2) / den : 30;
	if (!_fps || _fps > 240)
		_fps = 30;
	RETURN_HR_IF(MF_E_INVALIDMEDIATYPE, !SharedFrames::FormatCode(_format) || !_width || !_height || _width > NOTE10_MAX_WIDTH || _height > NOTE10_MAX_HEIGHT);

	RETURN_IF_FAILED(_allocator->InitializeSampleAllocator(10, type));

	// no phone image yet is not an error: black frames until the assistant sends some
	LOG_IF_FAILED(_frames.Ensure());
	_frames.SetWanted(_width, _height, _format, _fps, true);
	Note10Log(L"Stream start %ux%u %s %u fps (event %d)", _width, _height, _format == MFVideoFormat_NV12 ? L"NV12" : L"RGB32", _fps, queueEvent ? 1 : 0);

	if (queueEvent)
	{
		RETURN_IF_FAILED(_queue->QueueEventParamVar(MEStreamStarted, GUID_NULL, S_OK, nullptr));
	}
	_state = MF_STREAM_STATE_RUNNING;
	return S_OK;
}

HRESULT MediaStream::Stop()
{
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue || !_allocator);

	_frames.SetStreaming(false);
	Note10Log(L"Stream stop");
	RETURN_IF_FAILED(_allocator->UninitializeSampleAllocator());
	RETURN_IF_FAILED(_queue->QueueEventParamVar(MEStreamStopped, GUID_NULL, S_OK, nullptr));
	_state = MF_STREAM_STATE_STOPPED;
	return S_OK;
}

MFSampleAllocatorUsage MediaStream::GetAllocatorUsage()
{
	return MFSampleAllocatorUsage_UsesProvidedAllocator;
}

HRESULT MediaStream::SetAllocator(IUnknown* allocator)
{
	RETURN_HR_IF_NULL(E_POINTER, allocator);
	_allocator.reset();
	RETURN_HR(allocator->QueryInterface(&_allocator));
}

HRESULT MediaStream::SetD3DManager(IUnknown* manager)
{
	RETURN_HR_IF_NULL(E_POINTER, manager);

	// Note 10+: frames come from shared memory and are copied with the CPU, so samples stay in
	// system memory (no D3D manager on the allocator).
	return S_OK;
}

void MediaStream::Shutdown()
{
	_frames.SetStreaming(false);
	if (_queue)
	{
		LOG_IF_FAILED_MSG(_queue->Shutdown(), "Queue shutdown failed");
		_queue.reset();
	}

	_descriptor.reset();
	_source.reset();
	_attributes.reset();
}

// IMFMediaEventGenerator
STDMETHODIMP MediaStream::BeginGetEvent(IMFAsyncCallback* pCallback, IUnknown* punkState)
{
	//WINTRACE(L"MediaSource::BeginGetEvent");
	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);

	RETURN_IF_FAILED(_queue->BeginGetEvent(pCallback, punkState));
	return S_OK;
}

STDMETHODIMP MediaStream::EndGetEvent(IMFAsyncResult* pResult, IMFMediaEvent** ppEvent)
{
	//WINTRACE(L"MediaStream::EndGetEvent");
	RETURN_HR_IF_NULL(E_POINTER, ppEvent);
	*ppEvent = nullptr;
	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);

	RETURN_IF_FAILED(_queue->EndGetEvent(pResult, ppEvent));
	return S_OK;
}

STDMETHODIMP MediaStream::GetEvent(DWORD dwFlags, IMFMediaEvent** ppEvent)
{
	WINTRACE(L"MediaStream::GetEvent");
	RETURN_HR_IF_NULL(E_POINTER, ppEvent);
	*ppEvent = nullptr;
	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);

	RETURN_IF_FAILED(_queue->GetEvent(dwFlags, ppEvent));
	return S_OK;
}

STDMETHODIMP MediaStream::QueueEvent(MediaEventType met, REFGUID guidExtendedType, HRESULT hrStatus, const PROPVARIANT* pvValue)
{
	WINTRACE(L"MediaStream::QueueEvent");
	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_queue);

	RETURN_IF_FAILED(_queue->QueueEventParamVar(met, guidExtendedType, hrStatus, pvValue));
	return S_OK;
}

// IMFMediaStream
STDMETHODIMP MediaStream::GetMediaSource(IMFMediaSource** ppMediaSource)
{
	WINTRACE(L"MediaSource::GetMediaSource");
	RETURN_HR_IF_NULL(E_POINTER, ppMediaSource);
	*ppMediaSource = nullptr;
	RETURN_HR_IF(MF_E_SHUTDOWN, !_source);

	RETURN_IF_FAILED(_source.copy_to(ppMediaSource));
	return S_OK;
}

STDMETHODIMP MediaStream::GetStreamDescriptor(IMFStreamDescriptor** ppStreamDescriptor)
{
	WINTRACE(L"MediaStream::GetStreamDescriptor");
	RETURN_HR_IF_NULL(E_POINTER, ppStreamDescriptor);
	*ppStreamDescriptor = nullptr;
	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_descriptor);

	RETURN_IF_FAILED(_descriptor.copy_to(ppStreamDescriptor));
	return S_OK;
}

STDMETHODIMP MediaStream::RequestSample(IUnknown* pToken)
{
	//WINTRACE(L"MediaStream::RequestSample pToken:%p", pToken);

	// pace on the phone (30 or 60 fps); without phone image, black frames at about 20 fps
	_frames.WaitForNewFrame(50);

	winrt::slim_lock_guard lock(_lock);
	RETURN_HR_IF(MF_E_SHUTDOWN, !_allocator || !_queue);

	wil::com_ptr_nothrow<IMFSample> sample;
	RETURN_IF_FAILED(_allocator->AllocateSample(&sample));
	RETURN_IF_FAILED(sample->SetSampleTime(MFGetSystemTime()));
	RETURN_IF_FAILED(sample->SetSampleDuration(10000000 / (_fps ? _fps : 30)));

	RETURN_IF_FAILED(_frames.Fill(sample.get(), _format, _width, _height));

	if (pToken)
	{
		RETURN_IF_FAILED(sample->SetUnknown(MFSampleExtension_Token, pToken));
	}
	RETURN_IF_FAILED(_queue->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.get()));
	return S_OK;
}

// IMFMediaStream2
STDMETHODIMP MediaStream::SetStreamState(MF_STREAM_STATE value)
{
	WINTRACE(L"MediaStream::SetStreamState current:%u value:%u", _state, value);
	if (_state == value)
		return S_OK;
	switch (value)
	{
	case MF_STREAM_STATE_PAUSED:
		if (_state != MF_STREAM_STATE_RUNNING)
			RETURN_HR(MF_E_INVALID_STATE_TRANSITION);

		_state = value;
		break;

	case MF_STREAM_STATE_RUNNING:
		if (_state == MF_STREAM_STATE_PAUSED)
		{
			// the allocator is still initialized: just resume
			_state = value;
			break;
		}
		RETURN_IF_FAILED(Start(nullptr, false));
		break;

	case MF_STREAM_STATE_STOPPED:
		RETURN_IF_FAILED(Stop());
		break;

	default:
		RETURN_HR(MF_E_INVALID_STATE_TRANSITION);
		break;
	}
	return S_OK;
}

STDMETHODIMP MediaStream::GetStreamState(MF_STREAM_STATE* value)
{
	WINTRACE(L"MediaStream::GetStreamState state:%u", _state);
	RETURN_HR_IF_NULL(E_POINTER, value);
	*value = _state;
	return S_OK;
}

// IKsControl
STDMETHODIMP_(NTSTATUS) MediaStream::KsProperty(PKSPROPERTY property, ULONG length, LPVOID data, ULONG dataLength, ULONG* bytesReturned)
{
	WINTRACE(L"MediaStream::KsProperty len:%u data:%p dataLength:%u", length, data, dataLength);
	RETURN_HR_IF_NULL(E_POINTER, property);
	RETURN_HR_IF_NULL(E_POINTER, bytesReturned);
	winrt::slim_lock_guard lock(_lock);

	WINTRACE(L"MediaStream::KsProperty prop:%s", PKSIDENTIFIER_ToString(property, length).c_str());

	return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
}

STDMETHODIMP_(NTSTATUS) MediaStream::KsMethod(PKSMETHOD method, ULONG length, LPVOID data, ULONG dataLength, ULONG* bytesReturned)
{
	WINTRACE(L"MediaStream::KsMethod len:%u data:%p dataLength:%u", length, data, dataLength);
	RETURN_HR_IF_NULL(E_POINTER, method);
	RETURN_HR_IF_NULL(E_POINTER, bytesReturned);
	winrt::slim_lock_guard lock(_lock);

	WINTRACE(L"MediaStream::KsMethod method:%s", PKSIDENTIFIER_ToString(method, length).c_str());

	return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
}

STDMETHODIMP_(NTSTATUS) MediaStream::KsEvent(PKSEVENT evt, ULONG length, LPVOID data, ULONG dataLength, ULONG* bytesReturned)
{
	WINTRACE(L"MediaStream::KsEvent evt:%p len:%u data:%p dataLength:%u", evt, length, data, dataLength);
	RETURN_HR_IF_NULL(E_POINTER, bytesReturned);
	winrt::slim_lock_guard lock(_lock);

	WINTRACE(L"MediaStream::KsEvent event:%s", PKSIDENTIFIER_ToString(evt, length).c_str());
	return HRESULT_FROM_WIN32(ERROR_SET_NOT_FOUND);
}
