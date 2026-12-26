# PC IoT Remote v7.1.2

추가 하드웨어 없이 **Rust 단일 바이너리 PC 서버 + 폰(Android 앱 / PWA)** 로 PC 상태 확인·전원 예약·원격 화면·마우스/키보드·셸/파일 제어·온디바이스 AI 비서·알림 요약·QR 페어링·**기본 고정 도메인(`https://remote.koharu.live`) 외부 접속**·사진에서 QR 읽기·**실행할 때마다 자동 업데이트 확인(exe·apk 모두)** 까지 하는 로컬 WebSocket 리모컨.

```
pc-iot-remote/
├─ Cargo.toml, Cargo.lock, src/          Rust PC 서버 v7 (단일 정적 바이너리)
│   ├─ main.rs, args.rs                  CLI, 페어링 QR 배너(pcremote://pair...), graceful shutdown
│   ├─ ws.rs                             PIN 인증, 이벤트 브로드캐스트, 화면 뷰어 채널(바이너리 프레임)
│   ├─ control.rs                        명령 검증·디스패치 (power/volume/media/clipboard/shell/fs/proc/launch/input/update)
│   ├─ schedule.rs                       delay_sec 전원 예약 엔진 (내부 타이머 + Windows shutdown /t, 취소/브로드캐스트)
│   ├─ screen.rs                         Win32 GDI BitBlt+GetDIBits 캡처, 멀티모니터(origin_x/origin_y 포함 v3 프레임 헤더), 뷰어별 독립 설정, 박스 스케일, JPEG(jpeg-encoder), 프레임 diff 스킵
│   ├─ input.rs                          SendInput 마우스/키보드(유니코드 한글 입력, 키 조합 파서)
│   ├─ shell.rs, fsops.rs, procs.rs      셸 실행(타임아웃·출력 상한), 파일 CRUD(원자적 쓰기), 프로세스 목록/종료, 앱 실행/URL 열기
│   ├─ update.rs, sha256.rs              GitHub Releases 확인/다운로드/SHA-256 검증/Windows 자기 교체 + 재시작
│   ├─ tunnel.rs                         Cloudflare Quick Tunnel(cloudflared) 자식 프로세스·외부 URL/QR·공개 URL 검증
│   ├─ state.rs, telemetry.rs, platform.rs, gpu.rs, qr.rs, wol.rs, netinfo.rs, assets.rs
├─ static/                               임베드 PWA (텔레메트리 + 전원 지연/예약 + 원격 화면·터치패드·키보드 + ?pair= 페어링)
├─ tests/e2e.rs                          실제 바이너리를 띄우는 HTTP/WebSocket E2E 테스트 (20개)
├─ build-windows.bat, start.bat          Windows 빌드 / 실행 스크립트
├─ pc-iot-remote.exe                     (GitHub Release 자산) Windows x64 실행 파일
├─ .github/workflows/release.yml         v* 태그 → exe + apk + SHA256SUMS.txt 자동 릴리스
└─ android/                              Android 네이티브 앱 (Kotlin + Compose + Gemini Nano + CameraX/ML Kit QR + 사진 QR + 알림 리스너)
```

---

## 1. PC 서버 (Rust) — v3 기능 요약

1. **최적화** — LTO·codegen-units=1·panic=abort·strip, 바이너리 WebSocket 프레임(`0x01`+v3 헤더+JPEG, base64 없음), **화면 뷰어가 없으면 캡처 루프는 완전히 정지**(유휴 CPU ≈ 0%), 뷰어별 FPS/화질/스케일 적응형, 픽셀 해시가 같으면 프레임 스킵(인코딩·전송 생략), 텔레메트리/브로드캐스트 경로 `Arc` 공유.
2. **원격 화면 + 마우스/키보드** — Chrome 원격 데스크톱 스타일. Windows GDI 캡처(멀티 모니터 인덱스), **v3 바이너리 프레임 헤더에 모니터 원점(`origin_x`, `origin_y`)·전체 크기(`monitor_width`, `monitor_height`) 포함** → Android/PWA 직접 터치가 선택한 모니터의 가상 데스크톱 좌표로 정확히 매핑됩니다. `screen.start/stop/config/capture/monitors`, `mouse.*`, `key.type`(한글 유니코드), `key.press`(Ctrl+C / Ctrl+Shift+Esc / Alt+Tab / Win+D / Enter / F1..F12 등).
   - **멀티모니터 직접 터치**: `screen.monitors` / `screen.start` 응답에 `virtual_desktop{x,y,width,height}` 를 함께 주고, 각 모니터에 `origin_x/origin_y` 를 포함. 클라이언트는 탭 좌표를 `(monitor origin + 정규화 좌표 × 모니터 크기 − 가상 데스크톱 원점) ÷ 가상 데스크톱 크기` 로 변환해 `mouse.move{x,y}` 로 보냅니다(0,0 가정 제거). `mouse.move{monitor,x,y}` 로 서버가 직접 모니터 기준 좌표를 변환하는 방법도 지원합니다.
   - **뷰어별 독립 스트림 설정**: 각 연결이 자기 `ScreenConfig` 를 가지며(`fps` 1~15, `quality` 10~95, `scale` 0.25~1.0, `monitor` 0~15 로 클램프), 같은 설정끼리 묶어 캡처합니다. 한 뷰어가 탭을 나가거나 화면 설정을 바꿔도 다른 뷰어의 스트림은 끊기거나 바뀌지 않습니다. `screen_error` 는 보고 있는 뷰어에게만 전달됩니다.
3. **지연 전원 버그 수정** — `power.restart/shutdown/sleep/lock` 에 `delay_sec`(0~31,536,000초) 지원. Windows 재시작·종료는 `shutdown /r|/s /t <delay_sec>` 를 그대로 넘기고 예약 메타데이터를 추적해 텔레메트리·`power.status`·`scheduled_action` 이벤트로 카운트다운을 표시. `power.cancel` 은 내부 타이머(절전·잠금)와 Windows `shutdown /a` 를 모두 취소.
4. **최대 PC 제어 범위** — `shell.exec`, `fs.list/read/write/edit/mkdir/move/delete`, `proc.list/kill`, `app.launch`, `url.open`, `screen.capture`, `mouse.*`, `key.*`.
5. **QR 코드 로그인 + 사진 QR** — 시작 시 터미널에 `pcremote://pair?host=<LAN_IP>&port=<PORT>&pin=<PIN>&ver=7.1.2` QR 출력(+ 평문 주소·PIN 병기). Android 앱의 **QR 촬영**(CameraX + ML Kit Barcode Scanning) 또는 **사진에서 QR 읽기**(Android Photo Picker, 저장소 권한 0개)로 주소/PIN 자동 입력·자동 연결. 브라우저 PWA 는 `?pair=<pcremote://...>` 또는 `?pin=123456` URL 지원.
6. **자동 업데이트(PC + 앱)** — GitHub Releases 의 최신 릴리스(`pc-iot-remote.exe` / `pc-iot-remote.apk` / 선택 `SHA256SUMS.txt`)를 확인·다운로드·SHA-256 검증.
   - PC: `app.version` / `update.check` / `update.apply` 명령 + `--check-update` / `--update` / `--update-repo <owner/repo>` 플래그. Windows 는 실행 중 exe 를 `pc-iot-remote.exe.old` 로 옮기고 새 exe 를 배치한 뒤 새 프로세스를 띄우고 정상 종료(다음 시작 때 `.old` 정리).
   - **v6 실행 시 자동 확인(exe)**: 서버는 시작 직후 백그라운드 작업으로 `releases/latest` 를 **항상 확인**합니다(서버 기동을 막지 않음, 오프라인·타임아웃은 한 줄 로그 후 계속 실행). 새 버전이면 `새 버전 vX.Y.Z 발견!` 배너를 출력하고 기본으로 exe 를 내려받아 `SHA256SUMS.txt` 로 SHA-256 검증 후 교체·재시작합니다(`--no-auto-update` 는 알림만, `--no-update-check`/`PC_REMOTE_NO_UPDATE_CHECK=1` 은 확인 자체를 끔).
   - 앱: 설정 탭 **업데이트** 카드(현재 버전, 저장소, 업데이트 확인, 변경 사항, 다운로드 및 설치 + 진행률, SHA-256 검증, `FileProvider` + `REQUEST_INSTALL_PACKAGES` 로 설치 화면). **v6 실행 시 자동 확인(apk)**: 앱을 열 때마다 1회 논블로킹으로 확인해 새 버전이면 **`새 버전 vX.Y.Z가 나왔어요!` 다이얼로그**(변경 사항 요약 + 원탭 **`지금 업데이트`** → APK 다운로드·SHA-256 검증·설치 화면)를 바로 띄웁니다.
7. **외부 접속(LTE/5G) — 기본 고정 도메인** — v6 부터는 별도 옵션 없이 **`https://remote.koharu.live`** 가 기본 외부 주소입니다(시작 배너에 외부 접속 주소 + 외부 QR `pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=<PIN>&ver=7.1.2` + 브라우저 PWA URL 출력). `--public-url <URL>` 로 다른 주소로 바꾸고, `--public-url ""`(또는 `settings.set{key:"public_url",value:""}`)로 고정 도메인을 꺼서 LAN 전용으로 쓸 수 있습니다. `--tunnel` 은 `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:<PORT>` 를 자동 실행하고 `https://<이름>.trycloudflare.com` 주소를 실시간 파싱해 고정 도메인보다 우선 사용합니다. 서버 종료 시 `cloudflared` 자식 프로세스를 함께 종료하고, 인터넷 노출에 맞춰 **클라이언트 IP별 PIN 5회 오답 잠금**(`CF-Connecting-IP` / `X-Forwarded-For`, 로컬 프록시에서만 신뢰)을 적용합니다.

### 실행

| 방법 | 설명 |
| --- | --- |
| `pc-iot-remote.exe` 더블클릭 또는 `start.bat` | 바로 실행 (Rust 불필요) |
| `build-windows.bat` | Rust(1.85+)로 MSVC 네이티브 릴리스 빌드 → `pc-iot-remote.exe` 복사 |
| `cargo run --release -- --port 8765` | 직접 실행 |

```
Listening on http://0.0.0.0:8765/
========================================================
  PC IoT Remote 7.1.2
  PC: DESKTOP-XXXX  (Windows 11 ...)
========================================================
  폰에서 아래 주소를 여세요 (PC와 같은 Wi-Fi/LAN):
    http://192.168.0.12:8765/
    http://127.0.0.1:8765/

  페어링 PIN: 482913
  자동 업데이트 저장소: Koharu81/pc-iot-remote

  QR — Android 앱의 [QR 촬영]으로 스캔하면 주소·PIN이 자동 입력됩니다:
  pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver=7.1.2
  █▀▀▀▀▀█ ... (ANSI QR)
  (브라우저 PWA 로그인용: http://192.168.0.12:8765/?pair=pcremote%3A%2F%2Fpair%3F...)

========================================================
  외부 접속 주소 (LTE/5G · 인터넷): https://remote.koharu.live
  기본 고정 도메인 — 다른 주소는 --public-url <URL>, 해제는 --public-url ""
  외부 페어링 URI: pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=482913&ver=7.1.2
  브라우저 PWA: https://remote.koharu.live/?pin=482913
  외부 QR — Android 앱 [QR 촬영] 또는 [사진에서 QR 읽기]로 스캔:
  █▀▀▀▀▀█ ... (ANSI QR)
  보안: 이 주소는 PC를 인터넷에 노출합니다. 6자리 PIN을 유지하고, 5회 오답 시 해당 IP가 5분 잠깁니다.
========================================================
```

### 옵션

```
--host <주소>           바인딩 주소 (기본 0.0.0.0 = LAN 전체, 127.0.0.1 로 제한 가능)
--port <포트>           기본 8765 (0 = 임의 포트)
--pin <PIN>             고정 PIN (미지정 시 REMOTE_PIN 환경변수 또는 임의 6자리)
--qr / --no-qr          터미널 QR 강제 출력 / 미출력
--wol <MAC>             Wake-on-LAN 매직패킷 전송 후 종료
--broadcast <IP>        WOL 브로드캐스트 주소 (기본 255.255.255.255)
--wol-port <포트>       WOL UDP 포트 (기본 9)
--update-repo <o/r>     자동 업데이트 저장소 (owner/repo, 설정 파일에 저장)
                        기본값 Koharu81/pc-iot-remote · 환경변수 PC_REMOTE_UPDATE_REPO · 설정 파일 %APPDATA%\pc-iot-remote\config.json
--tunnel                Cloudflare Quick Tunnel(cloudflared) 자동 실행 → https://*.trycloudflare.com 외부 주소·QR 출력
                        환경변수 PC_REMOTE_TUNNEL=1 · config.json { "tunnel": true } 로도 활성화
--public-url <URL>      외부 주소 (Cloudflare Named Tunnel · Tailscale Funnel · 리버스 프록시)
                        미지정 시 기본 고정 도메인 https://remote.koharu.live · 빈 문자열("")이면 고정 도메인 끄고 LAN 전용
                        환경변수 PC_REMOTE_PUBLIC_URL · config.json { "public_url": "..." }
--no-update-check       실행 시 자동 GitHub 릴리스 확인 끄기 (환경변수 PC_REMOTE_NO_UPDATE_CHECK=1)
--no-auto-update        새 버전이 있으면 자동 적용하지 않고 알림만 (환경변수 PC_REMOTE_NO_AUTO_UPDATE=1)
--check-update          최신 릴리스 확인 후 종료 (업데이트 있으면 종료 코드 1, 실패 2)
--update                최신 릴리스 다운로드·검증·교체·재시작 (Windows)
-V, --version / -h, --help
```

업데이트 저장소는 앱의 **설정 → 업데이트** 에서도 바꿀 수 있습니다(`settings.set` → `%APPDATA%\pc-iot-remote\config.json` 저장). 릴리스를 배포할 저장소를 만들고 `v3.0.1` 같은 태그를 푸시하면 `.github/workflows/release.yml` 이 exe·apk·`SHA256SUMS.txt` 를 자동 첨부합니다(이미 같은 태그의 릴리스가 공개되어 있으면 자산을 덮어쓰지 않고 건너뜁니다).

### Windows 방화벽

폰에서 접속이 안 되면 8765 포트를 허용하세요(첫 실행 시 방화벽 창에서 **개인 네트워크** 체크). 관리자 PowerShell/CMD:

```bat
netsh advfirewall firewall add rule name="PC IoT Remote" dir=in action=allow protocol=TCP localport=8765
```

### 외부 접속 (LTE/5G · Cloudflare Tunnel / 공개 URL)

집 밖(모바일 데이터)에서도 PC에 연결할 수 있게 WAN 노출 경로를 제공합니다.

1. **Cloudflare Quick Tunnel — `--tunnel` (또는 `PC_REMOTE_TUNNEL=1`)**
   - `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:<PORT>` 자식 프로세스를 띄우고 stdout/stderr 를 실시간으로 읽어 `https://[a-z0-9-]+\.trycloudflare\.com` URL 을 찾습니다.
   - URL 이 나오면 터미널에 **외부 접속 주소**, `pcremote://pair?url=<퍼센트 인코딩>&pin=<PIN>&ver=7.1.2` **외부 QR**, 브라우저용 `https://.../?pin=<PIN>` 을 출력하고 서버 상태(`tunnel_url`)에 저장합니다.
   - 서버 종료(Ctrl+C · `update.apply` · SIGTERM) 시 `cloudflared` 자식 프로세스를 `kill` + `wait` 로 정리합니다.
   - `cloudflared` 설치 위치 탐색: `PATH` → 실행 파일 폴더(`cloudflared.exe`, `bin/cloudflared.exe`) → Windows `%LOCALAPPDATA%\Microsoft\WinGet\Links\cloudflared.exe`, `%LOCALAPPDATA%\cloudflared\cloudflared.exe`, `%PROGRAMFILES%\cloudflared\cloudflared.exe`, `C:\Cloudflared\bin\cloudflared.exe` (Linux/macOS 는 `/usr/local/bin`, `/usr/bin`, `/opt/homebrew/bin`, `~/.local/bin`).
   - 없으면 서버는 **LAN 모드로 계속 실행**하고 한 줄 안내를 출력합니다: `winget install --id Cloudflare.cloudflared -e` 또는 https://github.com/cloudflare/cloudflared/releases/latest
2. **기본 고정 도메인 — `https://remote.koharu.live` (v6 기본값)**
   - 옵션·설정이 없으면 서버는 항상 이 주소를 외부 접속 주소로 출력합니다. Cloudflare Named Tunnel(`cloudflared tunnel run` + DNS), Tailscale Funnel, Nginx/Caddy 리버스 프록시 등 이미 HTTPS 종단이 있는 주소를 그대로 지정하는 방식(`--public-url https://remote.koharu.live` 또는 `PC_REMOTE_PUBLIC_URL`)과 같으며, `wss://`·`ws://` 로 입력해도 `https://`·`http://` 로 정규화합니다.
   - `--public-url ""` 로 고정 도메인을 끌 수 있고, 이 설정은 `config.json` 에 `"public_url": ""` 로 저장됩니다(`settings.set {key:"public_url"|"tunnel"}` 으로 앱에서도 변경 가능, `tunnel` 은 다음 시작부터 적용. `config.json` 에 `"tunnel": true` 가 있으면 다음 시작부터 Quick Tunnel 이 고정 도메인보다 우선합니다).
3. **보안**
   - `--tunnel` 은 PC를 인터넷에 노출합니다. 기본 6자리 랜덤 PIN(`--pin` 으로 교체 가능)을 유지하고, 필요하면 실행할 때마다 PIN을 바꾸세요.
   - PIN 5회 오답 시 연결을 종료(4003)하는 기존 보호에 더해 **클라이언트 IP별 잠금**(10분 창 5회 실패 → 5분 잠금)을 추가했습니다. Cloudflare Tunnel 은 모든 연결이 `127.0.0.1` 에서 들어오므로, 직접 peer 가 루프백(`cloudflared`·로컬 리버스 프록시)인 경우에만 `CF-Connecting-IP` → `X-Forwarded-For` 첫 항목을 클라이언트 키로 사용하고, LAN 클라이언트처럼 비루프백 peer 가 직접 연결하면 위조 가능한 헤더를 무시합니다. 한 명이 5회 틀려도 다른 외부 사용자는 잠기지 않습니다.
   - 외부 접속이 필요 없을 때는 `--public-url ""` 로 고정 도메인을 끄면 LAN 전용으로만 열립니다(`--tunnel`·`PC_REMOTE_PUBLIC_URL`·config 의 `public_url` 이 없을 때).

### WebSocket 프로토콜 (`/ws`)

- 인증: 연결 직후 `{"type":"auth","pin":"482913"}` → 실패 5회면 종료(4003), 15초 내 미인증 시 종료(4008). 성공 응답에 `features`(volume/media/power/clipboard/screen/input/shell/fs/proc/launch/update_check/update_apply/schedule/tunnel), `version`, `update_repo` 포함. PIN 5회 오답 시 종료(4003), IP별 5회 실패 시 5분 잠금(`locked_out` + `retry_after_sec`).
- 텔레메트리(1초): `cpu`, `ram`, `disk`, `net`, `uptime`, `gpu`(+`gpu_error`), `volume`(+`volume_error`), **`scheduled`**(예약 전원 목록 + `remaining_sec`), `scheduled_count`.
- 이벤트: `scheduled_action` (예약/취소/만료 시 전체 목록), `scheduled_executed` (지연 절전·잠금 실행 결과), `screen_error`.
- 명령: `{"type":"cmd","id":"...","cmd":"...", ...인자}` → `{"type":"result","id":"...","ok":true,"data":{...}}`

| 분류 | 명령 |
| --- | --- |
| 볼륨/미디어 | `volume.get/set/step/mute_toggle/mute`, `media.play_pause/prev/next` |
| 클립보드 | `clipboard.set{text}` |
| 전원 | `power.lock{delay_sec?}`, `power.sleep{confirm,delay_sec?}`, `power.restart{confirm,delay_sec?,reason?}`, `power.shutdown{...}`, `power.cancel`, `power.status` |
| 화면 | `screen.start{fps?,quality?,scale?,monitor?}`, `screen.stop`, `screen.config{fps?,quality?,scale?,monitor?}`, `screen.capture{quality?,scale?,monitor?}` (단일 JPEG base64), `screen.monitors` (모니터 목록 + `virtual_desktop`) |
| 입력 | `mouse.move{x,y}`(가상 데스크톱 기준 절대 0~1) / `{x,y,monitor?}`(모니터 내부 기준 0~1) / `{dx,dy}`(상대), `mouse.click{button?,double?}`, `mouse.down/up{button?}`, `mouse.scroll{dy,dx}`, `key.type{text}`, `key.press{combo}` |
| 셸/파일/프로세스 | `shell.exec{command,shell?,cwd?,timeout_sec?}`, `fs.list{path?,depth?}`, `fs.read{path,offset_line?,max_lines?}`, `fs.write{path,content,create_dirs?}`, `fs.edit{path,old_text,new_text,replace_all?}`, `fs.mkdir{path}`, `fs.move{src,dst}`, `fs.delete{path,recursive?}`, `proc.list{filter?,limit?}`, `proc.kill{pid?|name?}`, `app.launch{target,args?}`, `url.open{url}` |
| 앱/설정/업데이트 | `app.version`(`tunnel`, `tunnel_url`, `public_url`, `remote_url` 포함), `settings.get`, `settings.set{key:"update_repo"|"public_url"|"tunnel",value}`, `update.check{repo?}`, `update.apply{repo?}` |

**전원 지연 규칙**
- `delay_sec` 은 0~31,536,000 정수(초). 생략 시 재시작/종료는 30초(안전 창), 절전/잠금은 0(즉시).
- Windows `power.restart/shutdown`: `shutdown /r|/s /t <delay_sec>` 로 OS 타이머에 위임(기존 예약은 자동 취소 후 재예약). `power.sleep/lock` 의 지연은 서버 내부 타이머(취소 가능).
- `power.cancel`: 내부 타이머 중단 + Windows `shutdown /a`. 취소할 것이 없으면 `not_scheduled`.
- Windows 가 아닌 OS: `power.*`(status 제외), `screen.*`(stop 제외), `mouse.*`, `key.*`, 볼륨/미디어/클립보드는 `unsupported` + "Windows에서만 지원됩니다" 오류. `shell.exec(sh)`, `fs.*`, `proc.*`, `app.launch`, `url.open`, `update.check` 는 Linux 등에서도 동작합니다.

**화면 바이너리 프레임 형식 (v3, `screen.start` 이후 해당 연결에만 전송)**

```
offset  size  field
0       1     0x01 (매직)
1       1     0x02 (JPEG + 모니터 원점 메타데이터; 구버전 0x01 30바이트 헤더도 디코더 호환)
2       8     seq            u64 little-endian (프레임 번호, 설정 그룹별)
10      4     width          u32 LE (스케일 후 JPEG 가로 픽셀)
14      4     height         u32 LE (스케일 후 JPEG 세로 픽셀)
18      8     ts_ms          u64 LE (캡처 시각, epoch ms)
26      4     jpeg_len       u32 LE
30      4     origin_x       i32 LE (캡처한 모니터의 가상 데스크톱 X 원점)
34      4     origin_y       i32 LE (캡처한 모니터의 가상 데스크톱 Y 원점)
38      4     monitor_width  u32 LE (스케일 전 모니터 전체 가로 픽셀)
42      4     monitor_height u32 LE (스케일 전 모니터 전체 세로 픽셀)
46      N     JPEG bytes
```

- `screen.start` 응답의 `data`: `{viewing, config, monitors:[{index,name,origin_x,origin_y,x,y,width,height,primary}], count, virtual_desktop:{x,y,width,height}, binary_header}`.
- `screen.monitors` 응답의 `data`: `{monitors:[...], count, virtual_desktop:{x,y,width,height}}`.
- 뷰어가 1명 이상일 때만 캡처 루프가 돌고, 0명이 되면 `Notify` 에서 대기(유휴 CPU ≈ 0%). 연결이 끊기면 자동으로 뷰어 해제.
- **뷰어별 독립 설정**: 스트리밍 설정(`fps 1~15`, `quality 10~95`, `scale 0.25~1.0`, `monitor 0~15`)은 각 연결의 `Conn.config` 에 저장되고, 서버는 같은 설정의 뷰어끼리 묶어 한 번 캡처해 해당 그룹에만 보냅니다. 한 클라이언트가 `screen.config` 를 바꾸거나 `screen.stop`/연결 종료해도 다른 뷰어의 설정·프레임·diff 상태는 그대로 유지됩니다. 느린 뷰어는 채널 용량 1로 오래된 프레임을 버립니다.
- **직접 터치 좌표 매핑**: 클라이언트는 프레임의 `origin_x/origin_y/monitor_width/monitor_height` 와 `screen.start` 응답의 `virtual_desktop` 으로
  `vx = (origin_x + nx × monitor_width − vd.x) ÷ vd.width`, `vy = (origin_y + ny × monitor_height − vd.y) ÷ vd.height`
  를 계산해 `mouse.move{x:vx,y:vy}` 로 보냅니다. 모니터가 `(0,0)` 에서 시작하지 않아도(오른쪽 보조 모니터, 음수 원점 모니터) 정확히 클릭됩니다. 구버전 v2 프레임(0x01)은 원점 0,0 으로 그대로 표시됩니다.

### 최적화 설계 (v2/v3)

- **Rust**: `opt-level=3`, `lto=true`, `codegen-units=1`, `strip=true`, `panic="abort"`. 의존성은 axum/tokio/serde_json/sysinfo/qrcode/rand + 순수 Rust `jpeg-encoder` + `base64` 뿐.
- **유휴 CPU ≈ 0%**: 인증 클라이언트 0명이면 텔레메트리·화면 캡처 루프 모두 정지(E2E 테스트 `idle_cpu_stays_near_zero_without_clients` 가 2.5초간 CPU 사용 < 0.15초 검증).
- **프레임 스킵**: 스케일된 RGB 버퍼 FNV-1a 해시 비교 → 화면이 그대로면 JPEG 인코딩과 전송을 건너뜀.
- **Android**: 릴리스 `isMinifyEnabled=true`, `isShrinkResources=true`(R8 + 리소스 축소, ML Kit/CameraX/OkHttp keep 규칙), ARM ABI 필터(arm64-v8a, armeabi-v7a → 에뮬레이터 x86 네이티브 제외), 화면 프레임은 `Channel(CONFLATED)` + `Dispatchers.Default` 에서 비트맵 디코딩(메인 스레드 디코딩 없음), 화면 탭 전용 StateFlow 로 프레임 수신 시 전체 화면 재구성 방지, AI 추천 칩은 쿨다운/디바운스(수동 2초·명령 완료 15초·상태 변화 90초).

### 빌드 (Windows)

```bat
:: Rust 1.85+ (https://rustup.rs)
build-windows.bat
:: 또는
cargo build --release --locked
```

### 테스트

```bash
cargo test --locked
```

- 단위 테스트 89개: `args`(8 — v6 `--no-update-check`/`--no-auto-update`/`--public-url ""` 포함), `control`(7), `tunnel`(4 — cloudflared 로그 URL 추출·외부 QR/페어링 URI(`ver=7.1.2`·기본 고정 도메인 URI)·공개 URL 정규화·설치 위치 탐색), `ws`(2 — 프록시 클라이언트 IP 키·IP별 PIN 잠금), `update`(14 — v6 고정 도메인 해석(기본·CLI/env/config·`""` 해제·tunnel 우선)·실행 시 업데이트 결정표·`startup_check_for`·config.json `"public_url": ""` 왕복 보존 포함), `schedule`(6, 지연 예약·취소·교체·브로드캐스트), `screen`(9: 설정 클램프 경계·v3 프레임 헤더(원점/모니터 크기)·구버전 v2 헤더 호환·**멀티모니터 가상 데스크톱 좌표 매핑**(오른쪽/음수 원점/단일)·박스 스케일·JPEG 인코딩·비Windows 오류), `input`(4, 키 조합 파서·인자 검증·`mouse.move{monitor}` 검증·비Windows), `fsops`(14, EOF 이후 라인 범위·한글 줄 읽기·**v7.1.1 Windows 실제 바탕화면 경로(SHGetKnownFolderPath·User Shell Folders 레지스트리·`%USERPROFILE%` 우선 폴백·유령 OneDrive 무시·`바탕 화면` 공백·`%VAR%` 확장·fs.write 저장 검증/경로/메시지)**·**v7.1.2 fs.mkdir 기존 디렉터리 `already_exists` 응답**·v7.1.0 특수 폴더 경로·**앱 별칭(디스코드/디코/discord→discord)**·**시작 메뉴 바로가기 매칭**·설치 경로·프로토콜 URI 포함), `shell`(5, 타임아웃·출력 절단·**MB 문자 경계 안전 절단**·UTF-8), `procs`(3), `update`(10, semver·릴리스 파싱·SHA-256·로컬 HTTP 목·리다이렉트·체크섬 불일치), `sha256`(1, 표준 벡터), `wol`(2), `gpu`(4), `qr`(1), `netinfo`(1), `main`(1), `telemetry` 포함.
- E2E 20개 (`tests/e2e.rs`): 정적 PWA 서빙, PIN 인증/오류/5회 잠금(4003), 텔레메트리 스키마(+`scheduled`), 2클라이언트 동일 브로드캐스트, ping/pong, 잘못된 메시지, 명령 검증, confirm 필수 + `delay_sec` 범위 검증, 비Windows `unsupported`, 수집기 재기동, `--wol`, CLI, **v2/v3**: `app.version`/features/예약 상태, WS 경유 `fs.write→read→edit→list→delete`·`proc.list`·`shell.exec(sh)`·settings·`screen.start` unsupported, 페어링 QR 배너(`pcremote://pair?...`+`?pair=`+ANSI QR), **무클라이언트 유휴 CPU 검증**, **v3.2.0**: `--public-url` 외부 배너·외부 QR, 터널 프록시(`CF-Connecting-IP`) IP별 잠금 격리, **v6.0.0**: 옵션 없이 기본 고정 도메인 배너·외부 QR(`ver=7.1.2`)·PWA URL, `--public-url ""` 해제 + `"public_url": ""` 영속(재실행에도 유지).
- Rust 컴파일러 경고 0개 (Linux x86_64 / Windows gnullvm 모두).

---

## 2. 폰에서 쓰기

### 방법 A — 브라우저 PWA (설치 불필요)

폰 Chrome에서 `http://<PC IP>:8765/` → PIN 입력(또는 `http://<PC IP>:8765/?pair=<pcremote://...>` 링크/QR) → "홈 화면에 추가". 라이트/다크 자동, 자동 재연결.
- v1 기능(텔레메트리, 볼륨, 미디어, 전원, 클립보드) + **전원 지연 선택(즉시/30초/5분/30분/1시간/3시간)** + **예약 카운트다운** + **원격 화면**(바이너리 프레임, 터치패드/직접 터치, 왼쪽·오른쪽 클릭, 텍스트 입력/키 버튼, 모니터·화질·크기·FPS 선택, FPS 표시).

### 방법 B — Android 네이티브 앱 (`android/`, 패키지 `live.koharu.pcremote`, v7.1.2)

- Kotlin 2.1.20 + Jetpack Compose, `minSdk 26`, `targetSdk 35`, `versionCode 10` / `versionName 7.1.2`. `pc-iot-remote.apk` 를 폰에 복사하거나 `adb install pc-iot-remote.apk` (v3 서명 키는 공개 저장소에 포함되지 않습니다 — 아래 서명 항목 참고).
- **연결 화면(v7.1.1)**: PC 주소 칸에는 처음부터 **기본 고정 도메인 `https://remote.koharu.live`** 가 채워져 있어 PIN만 넣고 연결하면 됩니다(주소를 지우거나 LAN `192.168.0.10:8765`·Quick Tunnel 주소로 바꾸거나 QR/사진 QR로 덮어쓸 수 있음). PC 주소/PIN 직접 입력 또는 **[QR 촬영] / [사진에서 QR 읽기]** (CameraX + ML Kit Barcode Scanning, 카메라 권한 거부 시에도 사진 QR은 사용 가능). 주소는 `192.168.0.10:8765`(LAN, 기본 `:8765`)와 `https://xxx.trycloudflare.com` / `remote.koharu.live` / `wss://...`(외부, 자동으로 `wss://.../ws`, `:8765` 를 붙이지 않음) 모두 지원. QR 은 `pcremote://pair?host=..&port=..&pin=..`, `pcremote://pair?url=<인코딩된 https://...>&pin=..&ver=..`, `https://.../?pin=..`, `wss://...?pin=..`, `http://ip:port/?pin=..` 모두 인식하며, 사진 QR 도 동일한 `QrPayload.parse` → 저장 → 자동 연결 경로를 탑니다. QR 을 찾지 못하면 `사진에서 QR 코드를 찾지 못했어요…`, 페어링 QR 이 아니면 `PC Remote 페어링 QR 코드가 아니에요.`, 로드 실패 시 `사진을 불러오지 못했어요…` 토스트를 표시합니다.
  - **사진에서 QR 읽기**: `ActivityResultContracts.PickVisualMedia()`(Photo Picker, 저장소 권한 0개) → 선택한 `Uri` 를 `Dispatchers.Default`/`IO` 에서 `InputImage.fromFilePath(context, uri)` + `BarcodeScanning`(QR 코드)으로 디코드하고 `scanner.close()` 로 정리합니다. 연결 화면의 `사진에서 QR 읽기` 버튼과 QR 스캐너 화면(카메라 오버레이·권한 거부 화면) 양쪽에 있습니다.
- **리모컨 탭**: v1 기능 + 전원 지연 칩(즉시/30초/5분/30분/1시간/3시간) + 확인 다이얼로그에 정확한 지연(`3시간 (10,800초) 뒤 · HH:mm:ss 예정`) + **예약된 전원 작업 카드**(남은 시간 카운트다운, 예약 취소).
- **화면 탭**: 원격 화면 캔버스.
  - **전체 화면 모드(v3.1.0)**: 미리보기 화면을 탭하면(또는 카드의 `전체 화면` 버튼) 앱 헤더·탭바와 Android 상태/내비게이션 바를 숨긴 몰입형 전체 화면으로 열립니다. `WindowInsetsControllerCompat` + `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`, 나올 때 `DisposableEffect` 로 시스템 바 복원, Android 뒤로 가기·`✕ 닫기` 로 종료. 전체 화면 안에서 터치패드/직접 터치 전환, 왼쪽/오른쪽 클릭, 키보드 패널(텍스트·키 버튼), `가로/세로 화면` 회전, `−/+/1:1` 확대·이동, 핀치 줌·팬이 모두 동작합니다.
  - **터치패드 모드**: 드래그=커서 상대 이동, 탭=왼쪽 클릭, 두 손가락 탭=오른쪽 클릭, 두 손가락 드래그=스크롤, 길게 눌러 드래그=왼쪽 버튼 누른 채 이동.
  - **직접 터치 모드**: 화면의 원하는 좌표를 탭하면 그 위치로 이동+클릭(현재 배율/이동 변환 반영, **선택한 모니터의 origin_x/origin_y·monitor_width/height·virtual_desktop 으로 가상 데스크톱 좌표를 계산**해 멀티모니터에서도 정확), 두 손가락 핀치=확대/축소(1~6배)+이동, 한 손가락 드래그=화면 이동. `−/+/1:1` 버튼은 두 모드 공용.
  - 툴바: 왼쪽/오른쪽 클릭, 키보드 텍스트 입력(한글 가능)+Enter/⌫/Tab/Esc/Win/Ctrl+C/Ctrl+V/Alt+Tab/↑↓←→, 모니터 선택(2대 이상), 화질 Q30/50/70/85, 크기 50/75/100%, FPS 2/5/8/12/15, FPS·해상도 표시.
  - 탭을 나가면 `screen.stop` → 서버 캡처 루프 정지(배터리·CPU 절약).
- **AI 탭 — 온디바이스 Gemini Nano 비서 (에이전트 루프 + 일반 대화 + 대화 목록 + 알림 요약)**:
  - 의존성 `com.google.mlkit:genai-prompt:1.0.0` (AICore). 상태 `AVAILABLE/DOWNLOADABLE/DOWNLOADING/UNAVAILABLE` + 모델 다운로드 진행률 + `warmup()`.
  - **일반 대화 + PC 도구 호출 통합 루프(최대 6단계)**: 요청마다 JSON 한 단계씩(`{"thought":...,"action":{...}}` 또는 `{"final":true,"reply":...}`) 출력. 일반 질문·코딩 Q&A·번역·글쓰기·잡담은 도구 없이 자연스러운 한국어로 답하고, PC 조작이 필요할 때만 도구 호출. 실행 기록을 다음 단계 컨텍스트로 넣어 `fs.read → fs.edit → shell.exec(테스트)` 같은 연쇄 작업 수행. 단계별 카드(실행 중/완료/실패/확인 대기/취소)와 **중지** 버튼.
  - **v3.1.0 Nano 프롬프트·파서 개선**: 시스템 프롬프트를 ~2 KB 이내의 압축 도구 목록 + 짧은 few-shot 예시로 축소하고, `getTokenLimit()`/`countTokens()` 로 한도(~4,000토큰)를 확인해 넘치면 `compact` 프롬프트로 자동 축약합니다. `parseStepResponse` 는 코드펜스·전후 설명·작은따옴표·후행 쉼표·잘린 JSON·`answer/message/text` 키 변형을 관대하게 파싱하고, **자연어 한국어 응답은 절대 버리지 않고 그대로 답변으로 표시**합니다. 파싱/모델 오류 시 말풍선 아래 **`원본 응답 보기`** 토글로 원문·finish reason·토큰 수·오류 코드를 확인할 수 있습니다.
  - **결정적 로컬 명령 라우터(v3.1.0)**: `볼륨 30`, `소리 키워/줄여`, `음소거/풀어`, `재생/일시정지/다음곡/이전곡`, `3시간 뒤 재시작`·`30분 후 종료`·`잠금`·`절전`·`예약 취소`(DelayParser), `상태 요약`/`CPU`/`GPU`/`메모리`, `카톡/디코 알림 요약` 같은 명백한 요청은 Gemini Nano 호출 없이(또는 짧은 전용 알림 요약 프롬프트로) 결정적으로 처리합니다. Nano가 오프라인·실패·비정상 JSON을 반환해도 이 경로로 동작합니다.
  - **지연 전원 안전 파서**: 모델의 `delay_sec` 를 결정적 한국어 파서(`3시간`, `1시간 30분`, `1시간반`, `2시간30분`, `30초`, `한 시간 반`, `두 시간`, `열두 시간`, `반 시간`, `하루/이틀/사흘`, `2주`, `뒤/후/있다/지나서` …)로 항상 교차 검증해 덮어쓰고, 모호하거나("잠깐 뒤", "몇 분 후", "내일", "아침 8시", "한 달", "삼십 분", "1.5시간") 계산 불가한 양(오버플로 포함)이면 즉시 실행하지 않고 되묻습니다. 명시적인 0(`0초 뒤`)만 즉시(0초) 예약으로 처리합니다. 확인 카드/다이얼로그에 동작·정확한 지연(`3시간 (10,800초)`), 예정 시각(`HH:mm:ss 예정`) 표시.
  - **자율성 모드**: `안전(기본)` — 읽기/조회/볼륨/미디어/클립보드/마우스·키보드/알림 자동, 전원·파일 쓰기/수정·셸·앱 실행·삭제·프로세스 종료 확인. `개발자 자동` — 쓰기/수정/셸/실행 자동, 전원·삭제·프로세스 종료만 확인.
  - **대화 목록(스레드)** — 로컬 JSON 파일(`filesDir/conversations.json`)에만 저장(외부 전송 없음, 최근 30개·스레드당 200턴·단계 출력 600자 상한). AI 탭 헤더의 **대화 목록 / 새 대화** 버튼, 목록 시트에 제목·메시지 수·마지막 시각·삭제. 첫 응답이 끝나면 Gemini Nano로 **16자 이내 한국어 제목**을 자동 요약(따옴표·구두점·라벨 제거, 실패/미지원 시 첫 질문 앞 16자 폴백).
  - **동적 추천 질문 칩** — 입력창 위 칩을 상황(텔레메트리·예약 전원·최근 명령/결과·시간대 아침/낮/저녁/밤/새벽·알림 수)에 맞춰 Gemini Nano가 JSON 배열(최대 4개, 각 20자)로 생성. 갱신 트리거는 AI 탭 진입·명령 완료·큰 상태 변화(쿨다운 90초)·`추천 새로고침` 버튼(2초)이며 미지원/실패 시 스마트 로컬 폴백(`음소거 풀어줘`, `프로세스 상위 목록 보여줘`, `전원 예약 취소해줘`, `방금 온 알림 정리해줘` 등).
  - **기기 알림 수집·요약 (`NotificationListenerService`)** — `RemoteNotificationListener` 가 게시된 알림을 **기기 메모리 링버퍼 최대 150건**에만 보관(그룹 요약·진행 중·포그라운드 알림 제외, 30초 내 동일 내용 병합). 외부 전송 없음, `알림 기록 지우기` 버튼 제공. AI 탭·설정 탭의 **알림 접근 권한 켜기** 버튼이 `ACTION_NOTIFICATION_LISTENER_SETTINGS` 를 엽니다. 로컬 도구 `notifications.list`/`notifications.summarize` 로 앱 별칭(`카톡/카카오톡→com.kakao.talk`, `디코/디스코드→com.discord`, `인스타→com.instagram.android`, `문자/메시지→메시징 앱`, `메일/지메일→Gmail 등`, `유튜브→com.google.android.youtube`, `텔레그램/밴드/네이버/토스/쿠팡/스팀`) 또는 앱 라벨 부분 일치로 필터링한 알림을 컨텍스트로 넣어 Gemini Nano가 요약(미지원 시 깔끔한 최근 목록 반환).
- **설정 탭**: 업데이트 카드(현재 `v7.1.2`, 저장소, 확인, 변경 사항, 다운로드 및 설치 + 진행률, `알 수 없는 앱 설치` 권한 안내), 알림 접근 카드, 정보(앱/서버 버전·OS·주소). 앱을 열 때마다 자동 확인하며 새 버전이면 **`새 버전 vX.Y.Z가 나왔어요!` 다이얼로그**(변경 사항 요약·`지금 업데이트`·`나중에`)가 즉시 뜹니다.

#### Android 빌드

요구: JDK 17, Android SDK Platform 35 + Build-Tools 35 (`ANDROID_HOME` 또는 `android/local.properties` 의 `sdk.dir`).

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleRelease
# 산출물: app/build/outputs/apk/release/app-release.apk
```

- **서명(공개 저장소 — 키/비밀번호 커밋 금지)**: `android/app/build.gradle.kts` 는 환경변수 `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` 또는 추적하지 않는 `android/keystore.properties`(`storeFile`, `storePassword`, `keyAlias`, `keyPassword`)에서 서명 정보를 읽습니다. 둘 다 없으면 **디버그 서명으로 폴백**해 `assembleRelease` 가 항상 설치 가능한 APK 를 만듭니다. `.jks`·`.keystore`·`keystore.properties`·`local.properties` 는 `.gitignore` 로 제외됩니다.
  - GitHub Actions Secrets: `KEYSTORE_BASE64`(jks 를 base64 로 인코딩), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` 를 설정하면 릴리스 워크플로가 그 키로 서명합니다. 없으면 자동으로 디버그 서명으로 폴백합니다.
  - 로컬 서명 릴리스 빌드 예: `KEYSTORE_PATH=$PWD/pcremote-release.jks KEYSTORE_PASSWORD=... KEY_ALIAS=pcremote KEY_PASSWORD=... ./gradlew :app:assembleRelease` 또는 `android/keystore.properties` 사용. `apksigner verify --print-certs` 로 v2 서명 확인.
- R8 활성화로 `android/gradle.properties` 의 JVM 힙을 너무 낮게 잡으면 R8 이 느려집니다. 현재 파일은 샌드박스 메모리 제약에 맞춰 `-Xmx1024m` 으로 두었고, 릴리스 워크플로가 CI 러너에서 `org.gradle.jvmargs` 를 `-Xmx2560m ...` 으로 자동 치환합니다.
- `proguard-rules.pro` 는 ML Kit GenAI/Barcode 리플렉션 전체 keep + CameraX/OkHttp/Compose 의 공개 API 및 consumer rule(AAR 내 `proguard.txt` / `META-INF/proguard/okhttp3.pro`) 확인 대한 보완 keep + org.json + 앱 JSON 모델(`net/ai/notif/update`·상태 클래스)을 유지합니다(대형 SDK 전체 `-keep class ** { *; }` 는 R8 메모리 폭주로 빌드 실패하여 피함).
- 단위 테스트 96개: `PlannerTest`(12), `AgentPlannerTest`(24 — v7.1.1 JSON 키 공백 트리밍·`fs.mkdir` 파싱·앱 실행 프롬프트 규칙 + v7.1.2 `fs.mkdir` 파일 경로 → `fs.write` 가드레일·compact 프롬프트 규칙 포함), `LocalIntentRouterTest`(12 — v7.1.1 앱 실행/웹사이트 열기 결정적 라우팅·파일 요청 비탈취 + v7.1.2 파일 생성 → `fs.write` 라우팅·폴더 생성 비탈취 포함), `DelayParserTest`(9), `ConversationStoreTest`(7), `NotificationFilterTest`(3), `ScreenTouchTest`(8), `QrPayloadTest`(8 — v3.2.0 `url=` 외부 터널 QR·`https://`/`wss://` 직접 URL·퍼센트 인코딩·커스텀 포트·v2/v3 프레임 헤더·업데이트 파싱), `WsUrlTest`(3 — `https://`→`wss://.../ws`, `http://`→`ws://.../ws`, 평문 IP→`ws://IP:8765/ws`, TLS 터널에 `:8765` 미부착, 맨 도메인→`wss://host/ws`), `PhotoQrResultTest`(3 — 사진 QR 결과 분류 Found/NoQr/InvalidPayload), `UpdateManagerTest`(4 — semver 비교 `3.0.0/3.2.0/6.0.0/7.0.0/7.1.0/7.1.1 < 7.1.2`, `7.1.2 == 7.1.2`, `7.1.3/7.2.0 > 7.1.2`, `parseRelease` 업데이트 판정(`6.0.0/7.1.1 → 7.1.2`)·자산/체크섬, 404 메시지 거부, `parseSums`), `WriteSummaryTest`(3 — v7.1.1 `fs.write` 단계 카드가 서버가 돌려준 실제 저장 경로를 표시).

#### 실기기(갤럭시 S26 울트라 / Windows PC) 첫 실행 확인 체크리스트

이 Linux 샌드박스에서 **실제 실행으로 검증하지 못한** 항목:

1. **Windows 화면 캡처(GDI)** — 멀티 모니터 목록/인덱스 선택, 스케일·화질별 프레임, 화면 변경이 없을 때 프레임 스킵 동작, 고해상도에서의 FPS/CPU.
2. **Windows 마우스/키보드 SendInput** — 다중 모니터 직접 터치 매핑(클라이언트 계산·`mouse.move{monitor}` 서버 변환)은 순수 함수 단위 테스트로만 검증됨. 실제 `SendInput` 절대좌표가 음수 원점·서로 다른 DPI 모니터에서 정확한지, 한글 `key.type` 이 실제 앱(메모장·카카오톡 PC 등)에 입력되는지, `Ctrl+Shift+Esc`/`Alt+Tab`/`Win+D` 같은 조합.
3. **Windows 지연 전원** — `power.restart/shutdown` 이 `shutdown /t <delay_sec>` 로 실제 예약되는지(관리자 권한 불필요), `power.cancel` 이 `shutdown /a` 로 취소되는지, `power.lock/sleep` 지연 내부 타이머.
4. **Windows `update.apply`** — 실행 중 exe 교체(`.old` → 새 exe → 새 프로세스 → 종료, 재시작 후 `.old` 삭제). 서명/백신 정책에 따라 이름 변경이 막히면 `replace_failed` 메시지를 반환하고 원래 파일로 복구합니다.
5. **CameraX + ML Kit QR 스캔** — 카메라 권한 요청/거부 흐름, 터미널 QR 실제 인식(QR 밀도·거리).
6. **R8 적용 릴리스 APK** — R8 빌드·서명 검증은 완료했지만 실기기에서 ML Kit GenAI(모델 다운로드·생성)·Barcode·CameraX 가 축소 빌드에서도 정상 동작하는지(리플렉션 크래시가 나면 `proguard-rules.pro` 에 해당 클래스 keep 추가).
7. **알림 접근(NotificationListenerService)** — 권한 켜기 후 카톡/디코 알림이 실제로 링버퍼에 잡히는지(Android 13+ 에서 "제한된 설정" 안내가 나오면 허용 필요), 잠금 화면 알림의 민감 정보 노출 여부.
8. **Gemini Nano 에이전트 루프 품질** — 6단계 도구 연쇄가 실제 모델에서 잘 동작하는지, 일반 대화와 도구 호출 분기, 제목 요약·추천 칩 JSON 준수율(실패 시 로컬 폴백 동작).
9. **자동 업데이트 저장소** — 기본 `Koharu81/pc-iot-remote` 는 공개이며 `v7.1.2` 릴리스(`pc-iot-remote.exe`, `pc-iot-remote.apk`, `SHA256SUMS.txt`)가 게시되어 있습니다. v7.1.2 은 v7.1.1·v7.1.0·v7.0.0·v6.0.0 에서 **실행 시 자동 업데이트**로 올라가는 릴리스입니다 — v7.1.1 exe 는 실행 시 자동으로 v7.1.2 exe 를 내려받아 SHA-256 검증 후 교체·재시작하고, v7.1.1 apk 는 열 때 `새 버전 v7.1.2가 나왔어요!` 다이얼로그로 APK 다운로드·설치 화면을 띄웁니다. Windows 에서의 실제 `update.apply`(exe 자기 교체·재시작)와 APK 다운로드·설치 화면은 실기기에서 확인이 필요합니다. **v3.x exe 는 실행 시 자동 확인 기능이 없으므로 v6 이상을 한 번 직접 내려받아 설치해야 하고, 그 다음부터 실행 시 자동 확인이 동작합니다.**
10. **`알 수 없는 앱 설치` 권한** — 설정으로 이동해 허용 후 설치 화면(FileProvider URI)이 정상적으로 뜨는지.
11. **최초 실행 시 Windows 방화벽 허용**과 폰·PC 같은 Wi‑Fi(LAN) 여부.
12. **외부 접속(`--tunnel` / `--public-url`) 실기기 검증** — 이 샌드박스에는 `cloudflared` 가 없어 실제 Quick Tunnel 생성·LTE/5G 회선에서의 `wss://*.trycloudflare.com` 연결·종료 시 자식 프로세스 정리·`CF-Connecting-IP` 기반 IP별 잠금은 단위/E2E(헤더 시뮬레이션)로만 검증했습니다. Windows PC에서 `winget install --id Cloudflare.cloudflared -e` 후 `pc-iot-remote.exe --tunnel` 으로 외부 주소·QR 생성과 폰 모바일 데이터 접속을 확인해야 합니다. Named Tunnel/Tailscale Funnel 주소도 실제 HTTPS 종단에서 확인 필요.
13. **사진에서 QR 읽기(Photo Picker)** — Android Photo Picker UI, 갤러리 사진(스크린샷·캡처)에서 `InputImage.fromFilePath` + ML Kit QR 디코드, R8 축소 APK 에서의 동작, 권한 요청 없는 흐름은 실기기(갤럭시) 확인이 필요합니다. 디코드 결과 분류(Found/NoQr/InvalidPayload)는 JVM 단위 테스트로 검증했습니다.

### 알려진 제한

- 화면 캡처·마우스/키보드·전원·볼륨·미디어·클립보드는 Windows 전용(다른 OS 에서는 `unsupported`).
- 안드로이드 앱은 `aapt2`/R8 산출물에 ARM ABI 만 포함(에뮬레이터 x86 은 릴리스 APK 에서 미지원).
- 업데이트 확인은 GitHub API 비인증 요청(시간당 60회 한도) — v6 부터 PC(exe)·앱(apk) 모두 **실행할 때마다 1회** 자동 확인합니다. 오프라인·한도 초과 등 실패는 조용히 무시(PC 는 한 줄 로그)하고 정상 실행을 계속합니다.
- 서로 다른 스트림 설정의 뷰어가 동시에 여러 명이면 설정 그룹별로 순차 캡처하므로 각 그룹의 실효 FPS 가 낮아질 수 있습니다(일반적 폰 1대 사용에서는 영향 없음).

### v7.1.2 변경 사항 (파일 생성 라우팅 수정 — fs.write vs fs.mkdir)

- **증상**: `바탕화면에 hello.txt 만들어줘` 처럼 파일 생성을 요청했는데 Gemini Nano 가 `fs.mkdir(path="바탕화면/hello.txt")` 를 골라 **hello.txt 라는 이름의 폴더**가 만들어졌습니다.
- **결정적 파일 생성 라우팅 (Android `LocalIntentRouter`)**: 파일 이름 + 확장자(`.txt`, `.md`, `.json`, `.csv`, `.log`, `.py`, `.js`, `.ts`, `.html`, `.css`, `.rs`, `.kt`, `.java`, `.c`, `.cpp`, `.bat`, `.ps1`, `.sh`, `.xml`, `.yaml`, `.yml`, `.ini`, `.toml`, `.sql`, `.env` 등)와 생성/저장 의도(`만들`, `생성`, `저장`, `작성`, `써`, `적어`)가 있는 요청은 Gemini Nano 호출 전에 `fs.write(path, content, create_dirs=true)` 로 바로 보냅니다.
  - `바탕화면에 hello.txt 만들고 거기에 안녕하세요 넣어서 저장해줘` → `fs.write(path="바탕화면/hello.txt", content="안녕하세요")`
  - `바탕 화면에 test.txt 만들어줘 내용: 반가워` → `fs.write(path="바탕 화면/test.txt", content="반가워")`
  - `다운로드 폴더에 notes.md 생성해줘` → `fs.write(path="다운로드/notes.md", content="")`
  - `문서에 a.txt 만들고 '안녕 세상' 저장해` → `fs.write(path="문서/a.txt", content="안녕 세상")`
  - `hello.txt 만들어줘` → `fs.write(path="hello.txt", content="")`
  - 폴더 이름은 그대로 유지(`바탕 화면` 은 공백 포함)하고, 특수 폴더 별칭은 기존 Windows Known Folder 해석(`바탕화면/다운로드/문서/사진/음악/동영상/홈`)으로 실제 폴더에 저장됩니다. 내용은 `내용: …`, 따옴표, `거기에 … 넣어서 저장`, `… 라고 써줘` 형태에서 추출합니다.
  - **가드레일**: 확장자 있는 파일 이름이 없으면(예: `바탕화면에 새폴더 폴더 만들어줘`, `폴더 만들어줘`) 라우팅하지 않습니다 → 모델의 `fs.mkdir` 가 그대로 폴더를 만듭니다. `디스코드 열어줘` 같은 앱 실행(`app.launch`), 파일 열기(`hello.txt 열어줘`), 라이브러리 이름(`next.js로 웹사이트 만들어줘`)도 파일 생성으로 탈취하지 않습니다.
- **`fs.mkdir` 파일 경로 하드 가드레일 (Android `AiPlanner`)**: 모델이 `fs.mkdir` 를 내면서 경로의 마지막 세그먼트가 파일 확장자(`.txt` 등)이고 사용자가 `폴더`/`디렉터리`/`디렉토리` 를 말하지 않았으면 **실행하지 않고 `fs.write(path, content, create_dirs=true)` 로 자동 재작성**합니다(내용은 요청 문장에서 추출, 없으면 `""`). `fs.mkdir("바탕화면/새폴더")` 처럼 진짜 폴더 경로는 그대로 `fs.mkdir` 로 실행됩니다. `parseStepResponse(raw, userRequest)` / `parseResponse(raw, userRequest)` 에 요청 문장을 넘겨 판정하며, `trimJsonKeys()`·`WriteSummaryTest` 는 그대로 유지합니다.
- **Nano 프롬프트 한 줄 추가**: compact 프롬프트에 `파일(.txt 등)=fs.write, 폴더=fs.mkdir.` 를 추가하고(compact ≤ 1,800자 유지), 일반 프롬프트에는 `파일(.txt 등 확장자)=fs.write(content 포함), 폴더=fs.mkdir.` 를 명시했습니다.
- **PC 서버 `fs.mkdir` 멱등 응답 (Rust `fsops.rs`)**: 이미 존재하는 디렉터리(예: `바탕화면`)를 대상으로 하면 실패하지 않고 `{ok:true, already_exists:true, created:false, path}` 를 돌려줍니다. 새 폴더는 `{ok:true, already_exists:false, created:true}`. 같은 이름의 일반 파일은 종전대로 `already_exists` 오류입니다. 단위 테스트 `mkdir_existing_directory_reports_already_exists` 추가.
- **버전/문서** — Rust `7.1.2`, Android `versionCode 10` / `versionName 7.1.2`, PWA 서비스워커 캐시 `pc-iot-remote-v7.1.2`, 외부 페어링 URI `ver=7.1.2`. `.github/workflows/release.yml` 은 변경하지 않았습니다.

### v7.1.1 변경 사항 (Windows 11 실제 바탕화면 경로 수정)

- **증상**: `바탕화면에 hello.txt 만들어줘` 가 "파일 생성"으로 성공했다고 답했지만 실제 바탕화면에는 파일이 없었습니다. v7.1.0 은 `OneDrive\Desktop` → `OneDrive\바탕화면` → `%USERPROFILE%\Desktop` 순서로 **추측**했고, OneDrive 를 지운 PC 에 남은 유령 `OneDrive\Desktop` 폴더(또는 `OneDrive\바탕 화면`처럼 공백이 있는 실제 경로와 다른 폴더)에 파일을 써 버렸습니다.
- **Windows Known Folder 우선 (Rust `fsops.rs`)**: `바탕화면/바탕 화면/데스크톱/Desktop`, `다운로드/Downloads`, `문서/내 문서/Documents`, `사진/그림/Pictures`, `음악/Music`, `동영상/비디오/Videos`, `홈/~` 를
  1. **`SHGetKnownFolderPath`**(`FOLDERID_Desktop`·`FOLDERID_Downloads`·`FOLDERID_Documents`·`FOLDERID_Pictures`·`FOLDERID_Music`·`FOLDERID_Videos`·`FOLDERID_Profile`) — Windows 탐색기가 실제로 보여 주는 폴더 — 으로 먼저 해석하고,
  2. 실패하면 `HKCU\Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders` 의 `Desktop` / `{374DE290-123F-4565-9164-39C4925E467B}` / `Personal` / `My Pictures` / `My Music` / `My Video` 값을 읽어 `%USERPROFILE%`·`%OneDrive%` 같은 `REG_EXPAND_SZ` 변수를 확장합니다(`expand_env_vars`),
  3. 그래도 없을 때만 폴백하며, **`%USERPROFILE%\Desktop` → `%USERPROFILE%\바탕 화면` → `%USERPROFILE%\바탕화면` 을 OneDrive 경로보다 먼저** 봅니다(유령 `OneDrive\Desktop` 이 있어도 `%USERPROFILE%\Desktop` 이 이깁니다). OneDrive 경로는 프로필 폴더가 전혀 없을 때만 마지막 수단이고, `OneDrive\바탕 화면\hello.txt` 처럼 사용자가 직접 OneDrive 경로를 적은 경우에만 그 안을 씁니다.
  - `%USERPROFILE%\OneDrive\바탕 화면` 처럼 입력 경로에 `%VAR%` 가 있으면 Windows 에서도 확장합니다. `fs.list/read/write/edit/mkdir/move/delete` 모두 같은 해석을 씁니다(`src/fsops.rs`, `windows` 크레이트 `Win32_UI_Shell`·`Win32_System_Registry` 기능 추가).
- **`fs.write` 저장 검증·정확한 경로 반환**: 파일을 쓴 뒤 `fs::metadata` 로 실제 존재·크기를 확인하고, canonical 절대 경로(`\\?\` 접두사 제거)와 `bytes`/`size`/`verified: true`/`message`(`저장 완료: C:\Users\...\Desktop\hello.txt (15 bytes)`)를 돌려줍니다.
- **Android 단계 카드에 실제 경로 표시**: `fs.write` 결과 요약이 서버의 `message`(또는 `path · N bytes 저장`)를 그대로 보여 줄 수 있게 `fmtWriteSummary` 를 추가했습니다(`Format.kt`, `PcRemoteViewModel.kt`). 이제 AI 탭 작업 카드에서 파일이 정확히 어디에 저장됐는지 바로 보입니다.
- **버전/문서** — Rust `7.1.1`, Android `versionCode 9` / `versionName 7.1.1`, PWA 서비스워커 캐시 `pc-iot-remote-v7.1.1`, 외부 페어링 URI `ver=7.1.1`. `.github/workflows/release.yml` 은 변경하지 않았습니다.

### v7.1.0 변경 사항 (앱 실행 라우팅·특수 폴더·JSON 키 공백 수정)

- **앱 실행 라우팅 (Android `LocalIntentRouter`)**: `디스코드 열어줘`, `디코 켜줘`, `크롬 실행해줘`, `카카오톡 열어`, `메모장 켜줘`, `유튜브 틀어줘`, `깃허브 열어줘` 같은 앱 실행·웹사이트 열기 요청을 Gemini Nano 호출 전에 결정적으로 `app.launch` / `url.open` 으로 보냅니다. 이전에는 Nano가 앱 이름을 파일 이름으로 착각해 `fs.list`/`fs.read`를 호출하고 "파일 찾기 실패"가 떴습니다.
  - 내장 별칭(한/영, 대소문자 무시): 디스코드/디코/discord→`discord`, 크롬→`chrome`, 엣지→`msedge`, 카카오톡/카톡→`kakaotalk`, 메모장→`notepad`, 계산기→`calc`, 그림판→`mspaint`, 탐색기/파일 탐색기→`explorer`, 작업 관리자→`taskmgr`, 설정→`ms-settings:`, 터미널→`wt`, 파워쉘→`powershell`, cmd/명령 프롬프트→`cmd`, vscode/브이에스코드→`code`, 스팀→`steam`, 스포티파이→`spotify`, 노션→`notion`, 슬랙→`slack`, 옵시디언→`obsidian`, 텔레그램→`telegram`.
  - 웹사이트: 유튜브→`https://www.youtube.com`, 네이버→`https://www.naver.com`, 구글→`https://www.google.com`, 깃허브/깃헙→`https://github.com`, 넷플릭스→`https://www.netflix.com`, 치지직→`https://chzzk.naver.com`, 숲/아프리카→`https://www.sooplive.co.kr`.
  - 별칭에 없는 앱 이름(`포토샵 열어줘`)도 파일·폴더·확장자·경로(`파일`, `.txt`, `.pdf`, `폴더`, `다운로드`, `문서`, `바탕화면`, `코드`, `C:\...`, URL)가 아니면 `app.launch`로 보냅니다 — Nano가 `fs.*`를 고르지 않습니다. 반대로 `test.txt 파일 열어줘`, `바탕화면 폴더 열어줘` 같은 파일 요청은 그대로 모델로 넘어갑니다.
  - Nano compact 프롬프트에 `앱 실행('열어줘/켜줘/실행')은 fs.* 금지, 반드시 app.launch 사용. 웹사이트는 url.open 사용.` 한 줄을 추가했습니다(compact 프롬프트 2.5KB 미만 유지).
- **PC 서버 `app.launch` 별칭·시작 메뉴 검색 (Windows)**: `디스코드`/`디코`/`discord` → `%LOCALAPPDATA%\Discord\Update.exe --processStart Discord.exe`(없으면 시작 메뉴 `Discord.lnk` → `discord://` 프로토콜), 크롬·엣지·카카오톡·코드·스팀·스포티파이·노션·슬랙·옵시디언·텔레그램 등은 알려진 설치 경로 → PATH → 시작 메뉴 바로가기(`%APPDATA%`·`%PROGRAMDATA%` Programs, `.lnk`/`.url`, 대소문자 무시 부분 일치) → 프로토콜 URI(`ms-settings:` 등) 순으로 찾아 실행합니다. 찾지 못하면 시도한 경로를 나열한 `not_found` 오류를 돌려줍니다.
- **한국어 특수 폴더 경로 (Rust `fs.*` 공통)**: `바탕화면/hello.txt`처럼 상대 경로로 들어오는 특수 폴더를 실제 사용자 폴더로 해석합니다 — 바탕화면/데스크톱/desktop→Desktop(OneDrive\Desktop 우선, 없으면 `%USERPROFILE%\Desktop`), 다운로드→Downloads, 문서→Documents, 사진/그림→Pictures, 음악→Music, 동영상→Videos, 홈/~→`%USERPROFILE%`. 이전에는 서버 실행 디렉터리(CWD) 기준 `...\pc-iot-remote\바탕화면`으로 만들어 실패했습니다. `fs.list/read/write/edit/mkdir/move/delete` 모두 같은 경로 해석을 씁니다.
- **Gemini Nano JSON 키 공백 트리밍 (Android `AiPlanner`)**: Nano가 `" args": { " path": "바탕화면" }`처럼 키 앞뒤에 공백을 넣어도 파싱 전에 모든 JSON 객체 키를 재귀적으로 `.trim()` 합니다(`" cmd"`→`"cmd"`, `" action"`→`"action"`). 값 문자열(`content` 등)의 공백은 그대로 보존합니다. 이전에는 `" args"` 키를 인식하지 못해 `파싱 오류: 사용할 수 없거나 인자가 잘못된 도구입니다: fs.mkdir`가 났습니다.
- **버전/문서** — Rust `7.1.0`, Android `versionCode 8` / `versionName 7.1.0`, PWA 서비스워커 캐시 `pc-iot-remote-v7.1.0`, 외부 페어링 URI `ver=7.1.0`. `.github/workflows/release.yml` 은 변경하지 않았습니다.

### v7.0.0 변경 사항 (실행 시 자동 업데이트 테스트 릴리스)

- **기능 변경 없음** — v6.0.0 의 기본 고정 도메인(`https://remote.koharu.live`, Cloudflare Named Tunnel `pc-remote`)·실행 시 자동 업데이트 확인(exe·apk)을 그대로 유지하고 버전만 올린 릴리스입니다.
- **v6 → v7 자동 업데이트 실기기 테스트용** — `v6.0.0` 이 설치된 Windows PC(`pc-iot-remote.exe`)와 Galaxy S26 Ultra(`pc-iot-remote.apk`)가 실행할 때 새 버전 `v7.0.0` 을 발견하고 자동으로 내려받아 교체·설치하는지 확인합니다. Android 서명 키(`CN=Koharu PC Remote`)는 v6 와 동일하므로 기존 앱 위에 덮어 설치됩니다.
- **버전/문서** — Rust `7.0.0`, Android `versionCode 7` / `versionName 7.0.0`, PWA 서비스워커 캐시 `pc-iot-remote-v7.0.0`, 외부 페어링 URI `ver=7.1.0`.

### v6.0.0 변경 사항 (고정 도메인·실행 시 자동 업데이트)

- **기본 고정 도메인 `https://remote.koharu.live`** — Rust 서버는 `--public-url`·`PC_REMOTE_PUBLIC_URL`·`config.json` 이 없으면 시작 배너에 고정 도메인 외부 접속 주소·외부 페어링 URI(`pcremote://pair?url=https%3A%2F%2Fremote.koharu.live&pin=<PIN>&ver=6.0.0`)·외부 QR·브라우저 PWA 주소(`https://remote.koharu.live/?pin=<PIN>`)를 출력합니다. `--public-url ""`(또는 `settings.set public_url ""`)로 끄면 `"public_url": ""` 로 저장되어 LAN 전용으로 동작하고, `--tunnel`/`PC_REMOTE_TUNNEL=1`/config `tunnel` 이 있으면 Quick Tunnel 이 우선합니다. LAN 주소·QR 은 그대로 함께 출력됩니다.
- **PC(exe) 실행 시 자동 업데이트 확인** — 서버 시작 직후 백그라운드로 `releases/latest` 를 항상 확인(≠ 기동 차단 없음, 오프라인·타임아웃은 한 줄 로그 후 계속). 새 버전이면 `새 버전 vX.Y.Z 발견!` 배너 후 기본으로 다운로드 → `SHA256SUMS.txt` SHA-256 검증 → Windows exe 교체·재시작(`--no-auto-update` 는 알림만, `--no-update-check`·`PC_REMOTE_NO_UPDATE_CHECK=1` 은 확인 끔). 재시작 직후 포트가 아직 잡혀 있으면 최대 5초 재시도(`bind_with_retry`).
- **Android(apk) 실행 시 자동 업데이트 확인** — `PcRemoteViewModel` `init` 에서 앱을 열 때마다 1회 논블로킹으로 확인(오프라인에도 오류·토스트 없음). 새 버전이면 **`새 버전 vX.Y.Z가 나왔어요!`** 다이얼로그(변경 사항 요약·SHA-256 검증 가능 여부·`지금 업데이트`·`나중에`)를 바로 표시하고 `지금 업데이트` 는 APK 다운로드 → SHA-256 검증 → `FileProvider` 설치 화면을 엽니다. 설정 탭의 수동 `업데이트 확인` 도 유지.
- **Android 기본 PC 주소** — 연결 화면 주소 칸이 처음부터 `https://remote.koharu.live` 로 채워져 있고(placeholder 도 갱신), LAN `192.168.x.x:8765`·Quick Tunnel·QR/사진 QR 덮어쓰기는 그대로 동작합니다.
- **버전/문서** — Rust `6.0.0`, Android `versionCode 6` / `versionName 6.0.0`, PWA 서비스워커 캐시 `pc-iot-remote-v6.0.0`, 외부 페어링 URI `ver=6.0.0`.

### v3.2.0 변경 사항 (외부 터널·사진 QR)

- **LTE/5G 외부 접속 (`--tunnel`)** — `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:<PORT>` 자동 실행, `https://<이름>.trycloudflare.com` URL 실시간 파싱, 외부 접속 주소·외부 QR(`pcremote://pair?url=<퍼센트 인코딩 https://...>&pin=<PIN>&ver=3.2.0`)·브라우저 PWA 주소(`https://.../?pin=<PIN>`) 출력, 서버 종료 시 `cloudflared` 정리. `cloudflared` 가 없으면 설치 안내(`winget install --id Cloudflare.cloudflared -e`, GitHub 릴리스 URL)만 출력하고 LAN 서버는 계속 실행.
- **공개 URL (`--public-url`)** — Cloudflare Named Tunnel·Tailscale Funnel·리버스 프록시 주소를 직접 지정. `PC_REMOTE_PUBLIC_URL`, `config.json`(`tunnel`, `public_url`), `settings.set{key:"public_url"|"tunnel"}` 으로도 설정. `app.version`/`settings.get`/`features.tunnel` 에 `tunnel_url`·`public_url`·`remote_url` 노출.
- **인터넷 노출 보호** — 클라이언트 IP별 PIN 잠금(10분 창 5회 실패 → 5분 잠금, `locked_out` + `retry_after_sec`). 로컬 루프백 프록시(`cloudflared` 등)에서만 `CF-Connecting-IP`/`X-Forwarded-For` 를 신뢰하고 직접 LAN 연결의 위조 헤더는 무시해, 터널 뒤 한 명의 오답이 전체를 잠그거나 잠금이 우회되지 않게 함.
- **Android 외부 주소 입력·정규화** — `https://xxx.trycloudflare.com`·`remote.koharu.live`·`wss://...` 입력 시 `wss://<host>[:port]/ws` 로 자동 연결(터널 URL 에 `:8765` 를 붙이지 않음). 맨 IPv4/로컬호스트는 종전처럼 `ws://IP:8765/ws`.
- **QR 페이로드 확장** — `QrPayload` 가 `pcremote://pair?url=<인코딩된 https/wss URL>&pin=...&ver=...` 와 `https://.../?pin=...`, `wss://...?pin=...`, `?pair=` 중첩을 모두 파싱(커스텀 포트·443 기본 포트 처리 포함).
- **사진에서 QR 읽기** — `ActivityResultContracts.PickVisualMedia()`(Photo Picker, 저장소 권한 0개)로 고른 사진을 `Dispatchers.Default`/`IO` 에서 `InputImage.fromFilePath` + ML Kit `BarcodeScanning`(QR)으로 디코드 → 동일한 `QrPayload.parse` → 저장 → 자동 연결. 연결 화면과 QR 스캔 화면(카메라 오버레이·권한 거부 화면) 모두에 `사진에서 QR 읽기` 버튼 추가, QR 없음/로드 실패/비페어링 QR 한국어 토스트 안내.
- **버전/문서** — Rust·Android `3.2.0` (`versionCode 5`), PWA 서비스워커 캐시 `pc-iot-remote-v3.2.0`, ProGuard 에 `InputImage`/`BarcodeScanning`/`qr` 패키지 keep 추가, README 외부 접속·보안·실기기 체크리스트 갱신.

### v3.1.0 변경 사항 (실기기 피드백)

- **AI가 요청을 이해하지 못하는 문제 수정**: v3.0.0 에이전트 프롬프트(~5–6 KB, 도구 목록 전체 산문 + 10개 규칙 + 긴 대화/도구 기록)가 Gemini Nano 의 ~4,000토큰 컨텍스트에 비해 크고 복잡해 모델이 "요청을 이해하지 못했습니다"로 답하거나 JSON 이 아닌/깨진 출력을 내던 문제를 압축 프롬프트(도구 목록 한 줄씩 + 예시 4개, ≤2 KB) + `getTokenLimit()`/`countTokens()` 예산 점검으로 고쳤습니다. 제목 요약이 잘 되던 이유(짧은 플레인 프롬프트)와 같은 형태로 맞췄습니다.
- **모델 출력을 절대 버리지 않음**: 자연어 한국어 응답은 그대로 답변으로 표시하고, 코드펜스·전후 설명·작은따옴표·후행 쉼표·잘린 JSON·`answer/message/text` 키 변형·`tool_call/arguments` 형태·`volume_unmute` 같은 cmd 별칭도 관대하게 파싱합니다. `parseStepResponse` 의 `요청을 이해하지 못했어.` 대체 문구 제거.
- **결정적 로컬 명령 라우터**: 볼륨/음소거, 미디어, 전원+DelayParser, 상태 요약, 알림 요약을 모델 없이도 처리(모델 실패·오프라인 시 안전망). 알림 요약은 짧은 전용 프롬프트로 Nano 에 요청하고 실패 시 목록 폴백.
- **원본 응답 보기**: 파싱/모델 오류 말풍선에 접이식 `원본 응답 보기`(원문·finish reason·토큰 수·오류 코드) 추가, 대화 JSON 에 저장(`diagnostics`, 2,000자 상한).
- **화면 전체 화면 모드**: 화면 탭 미리보기를 탭하면 앱 헤더·탭바·Android 상태/내비 바를 숨긴 몰입형 전체 화면으로 열림. 터치패드/직접 터치, 좌/우 클릭, 키보드 패널, 가로/세로 회전, 확대/이동, `✕ 닫기`·뒤로 가기 종료, 나가면 시스템 바 복원.

### v3.0.0 변경 사항 (버그 수정)

- **멀티모니터 직접 터치 좌표**: v3 프레임 헤더(46바이트, `origin_x/origin_y/monitor_width/monitor_height`)와 `screen.monitors`/`screen.start` 의 `virtual_desktop` 을 추가하고, Android(`ScreenTouch`)·PWA 가 가상 데스크톱 기준 정규화 좌표를 계산해 `mouse.move` 로 보내도록 수정(0,0 원점 가정 제거). 구 v2 30바이트 헤더도 호환.
- **뷰어별 독립 스트림 설정 / 안정적인 상태**: 전역 공유 설정을 연결별 `ScreenConfig` 로 교체, 설정 그룹별 캡처·diff·seq 트래커 분리, `screen.config`/`screen.stop`/연결 종료가 다른 뷰어에 영향 없음, 비뷰어에게 `screen_error` 토스트 안 감, 전체 설정 경계 클램프(fps/quality/scale/monitor) 단위 테스트 보강.
- **Rust UTF-8 경계 안전 절단**: `shell.exec` 출력이 바이트 상한에서 MB 문자를 반쯤 자를 때 깨진 U+FFFD 를 내던 문제를 수정(미완성 꼬리 시퀀스만 제거, 중간의 진짜 비 UTF-8 은 lossy 유지), 잘림 판정도 보정. `fs.read` 의 EOF 이후 `end_line` 이 `start_line` 보다 작아지던 문제 수정.
- **DelayParser 엣지케이스**: 띄어쓰기 없는 `1시간반`/`2시간30분`, `0초`(즉시 0초 예약) 처리, `내일`/`모레`/`오늘`/`아침`/`8시`/`한 달` 같은 시각·달력 표현은 즉시 실행이 아니라 `Ambiguous`, 거대 숫자·오버플로·사이노 한국어 수사(`삼십 분`)·소수(`1.5시간`)·잘못된 `반 분` 도 `Ambiguous`, `사흘`~`열흘`·`2주` 지원.
- **AgentPlanner / 상태 파싱**: 예약 시간 표시의 `roundToInt` 오버플로 → `roundToLong`, `mouse.move{monitor,x,y}` 계획 지원 및 범위 검증.
- **ConversationStore**: 제목·메시지 절단이 이모지 서로게이트 쌍을 깨지 않게 안전 절단, 로드 시에도 대화 30개·턴 200개 상한 적용, 공백/빈 JSON 방어.
- **NotificationFilter**: 유니코드 공백( NBSP·전각 공백 등) 정규화, `formatList(items, max≤0)` 예외 방지.
- **QrPayload**: `pcremote://pair` 정확한 액션만 허용(`pairing` 등 거부), 쿼리 값 퍼센트 디코딩, IPv6 대괄호 뒤 잘못된 포트 거부, `#fragment` 제거.
- **R8 ProGuard keep 규칙**: ML Kit GenAI/Barcode 전체 keep + CameraX/OkHttp/Compose 공개 API·consumer rule 보완 + org.json + 앱 JSON 모델 keep, 메타데이터 속성 keep. R8 릴리스 빌드 성공 확인.
- **빌드/보안 위생**: `build.gradle.kts` 하드코딩 키스토어 비밀번호 제거(환경변수/추적 안 되는 `keystore.properties`, 미설정 시 디버그 서명 폴백), 릴리스 워크플로가 GitHub Actions Secrets 로 서명, 강화된 `.gitignore`, Rust 컴파일러 경고 0개.
