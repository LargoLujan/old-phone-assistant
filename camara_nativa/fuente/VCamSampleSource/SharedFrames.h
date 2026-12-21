#pragma once
// Note 10+: frames sent by the Note assistant (Python) through shared memory.
//
// The section is created by whichever media-source instance starts streaming:
//  - inside the Windows Frame Server service (LocalService, session 0): "Global\Note10Cam_v1",
//    with a DACL that lets the interactive user write to it;
//  - in a normal user process (test harness): falls back to "Local\Note10Cam_v1".
// The assistant only OPENS the section (Global first, then Local) and writes frames into it.
//
// Header layout (little endian, must match note10cam.py):
//   0 magic u32 'N10C'   4 version u32
//   8 wantWidth u32     12 wantHeight u32   16 wantFormat u32 (1 NV12, 2 RGB32)   20 streaming u32
//  24 consumerTick u64 (GetTickCount64 of the last sample request)   32 consumerFrames u64
//  40 producerTick u64 (GetTickCount64 of the last frame written)
//  48 frameWidth u32   52 frameHeight u32   56 frameFormat u32   60 frameStride u32
//  64 frameSeq u64 (odd while the producer writes)   72 frameCount u64
// Pixel data starts at NOTE10_HEADER_SIZE: NV12 = Y plane (stride * height) then UV plane
// (stride * height / 2); RGB32 = BGRA rows (stride >= width * 4), top-down.
// A frame older than NOTE10_STALE_MS is not shown (black instead).

#define NOTE10_MAGIC 0x4331304E
#define NOTE10_VERSION 1
#define NOTE10_MAX_WIDTH 3840
#define NOTE10_MAX_HEIGHT 2160
#define NOTE10_HEADER_SIZE 4096
#define NOTE10_DATA_SIZE (NOTE10_MAX_WIDTH * NOTE10_MAX_HEIGHT * 4)
#define NOTE10_TOTAL_SIZE (NOTE10_HEADER_SIZE + NOTE10_DATA_SIZE)
#define NOTE10_FORMAT_NV12 1
#define NOTE10_FORMAT_RGB32 2
#define NOTE10_STALE_MS 1500

#pragma pack(push, 8)
struct Note10Header
{
	uint32_t magic;
	uint32_t version;
	volatile uint32_t wantWidth;
	volatile uint32_t wantHeight;
	volatile uint32_t wantFormat;
	volatile uint32_t streaming;
	volatile uint64_t consumerTick;
	volatile uint64_t consumerFrames;
	volatile uint64_t producerTick;
	volatile uint32_t frameWidth;
	volatile uint32_t frameHeight;
	volatile uint32_t frameFormat;
	volatile uint32_t frameStride;
	volatile uint64_t frameSeq;
	volatile uint64_t frameCount;
	volatile uint32_t wantFps;      // offset 80 (added 7-12-2026): frame rate the app asked for; 0 = old DLL = 30
	uint32_t reserved;
};
#pragma pack(pop)
static_assert(sizeof(Note10Header) == 88, "Note10Header layout");

// Small file log in C:\ProgramData\Note10Cam\camara.log (only if that folder exists:
// the installer creates it writable by the camera services). ETW needs admin to read.
void Note10Log(const wchar_t* format, ...);

class SharedFrames
{
	HANDLE _map;
	uint8_t* _view;
	bool _global;
	volatile uint64_t _lastSeq;
	uint64_t _delivered;
	uint64_t _real;

	Note10Header* Header() const { return (Note10Header*)_view; }
	static void FillBlack(BYTE* scan0, LONG pitch, uint32_t code, UINT width, UINT height);

public:
	SharedFrames() : _map(nullptr), _view(nullptr), _global(false), _lastSeq(0), _delivered(0), _real(0) {}
	// The view is only unmapped here, when nothing can be using the stream anymore.
	~SharedFrames();

	static uint32_t FormatCode(REFGUID format);
	HRESULT Ensure();
	bool IsGlobal() const { return _global; }
	void SetWanted(UINT width, UINT height, REFGUID format, UINT fps, bool streaming);
	void SetStreaming(bool streaming);
	// Waits up to maxWaitMs for a frame newer than the last one delivered (call it without holding any lock).
	void WaitForNewFrame(DWORD maxWaitMs);
	// Copies the latest frame into the sample (or black if none is fresh and matches the size/format).
	HRESULT Fill(IMFSample* sample, REFGUID format, UINT width, UINT height);
};
