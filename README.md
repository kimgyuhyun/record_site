# record_site — LoL 전적 검색 사이트

Riot Games API 를 기반으로 한 **리그 오브 레전드(LoL) 전적 검색 · 통계 서비스**입니다.
소환사 검색부터 매치 상세 · 타임라인, 실시간 인게임 정보, 챔피언 통계 · 티어리스트, 상위 티어 랭킹까지
OP.GG 스타일의 전적 사이트 기능을 직접 구현했습니다.

> 🌐 서비스 주소: **https://kdagg.kozow.com** (Oracle Cloud arm64 서버에 자동 배포)

![아키텍처 요약](docs/images/architecture.svg)

그림 번호 → [1 갱신 작업 큐](#1-비동기-전적-갱신-작업-큐-redis) · [3 레이트 리미터](#3-공유-레이트-리미터) · [4 랭킹 스냅샷](#4-랭킹-스냅샷-스케줄러) · [5 캐시](#5-redis-캐시) · 망 구성 상세는 [아키텍처](#아키텍처)

---

## 주요 기능

| 영역 | 기능 |
|------|------|
| **전적 검색** | Riot ID(`게임명#태그`)로 소환사 조회, 랭크 티어 · 최근 전적 요약 |
| **매치 히스토리** | 매치 목록 · 상세 요약, 큐 타입 필터, **타임라인**(아이템 빌드 순서 · 스킬 선마 순서) |
| **전적 갱신** | 비동기 작업 큐 기반 갱신 + **진행률 실시간 폴링** (아래 [핵심 설계](#핵심-설계) 참고) |
| **실시간 인게임** | 스펙테이터 API 로 현재 진행 중인 게임 정보 조회 |
| **챔피언 숙련도** | 소환사별 챔피언 마스터리 |
| **챔피언 통계** | 챔피언 티어리스트, 챔피언별 상세(스킬 · 스킨 · 스탯), 무료 로테이션 |
| **챔피언 팁** | 커뮤니티 팁 작성 · 수정 · 삭제(비밀번호 기반) · 추천 · 신고 |
| **랭킹** | 상위 티어 사다리(ladder) 주기적 스냅샷 랭킹 |
| **정적 데이터** | 아이템 · 룬 정보 (Data Dragon 연동) |

---

## 기술 스택

### Backend

![Java](https://img.shields.io/badge/Java-21-007396?style=flat-square&logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-02303A?style=flat-square&logo=gradle&logoColor=white)
![Hibernate](https://img.shields.io/badge/JPA%20%2F%20Hibernate-59666C?style=flat-square&logo=hibernate&logoColor=white)
![QueryDSL](https://img.shields.io/badge/QueryDSL-5.0-4479A1?style=flat-square)
![MyBatis](https://img.shields.io/badge/MyBatis-3.0-C74634?style=flat-square)
![Flyway](https://img.shields.io/badge/Flyway-CC0200?style=flat-square&logo=flyway&logoColor=white)
![MySQL](https://img.shields.io/badge/MySQL-8.4-4479A1?style=flat-square&logo=mysql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-DC382D?style=flat-square&logo=redis&logoColor=white)

- **Java 21**, **Spring Boot 3.5.16** (Gradle)
- **Spring Data JPA** + Hibernate (`ddl-auto: validate` — 스키마는 코드가 아닌 마이그레이션으로만 관리)
- **QueryDSL 5.0** — 동적 · 타입 안전 조회 및 projection
- **MyBatis 3.0** — 복잡 조회/통계용
- **Flyway** — DB 스키마 마이그레이션(MySQL)
- **Redis** — 캐시(Spring Cache) + 전적 갱신 작업 큐
- **MySQL 8.4**
- Spring Boot Actuator (health) + **Micrometer** Prometheus 메트릭, spring-dotenv, Lombok

### Frontend

![React](https://img.shields.io/badge/React-19-61DAFB?style=flat-square&logo=react&logoColor=black)
![Vite](https://img.shields.io/badge/Vite-7-646CFF?style=flat-square&logo=vite&logoColor=white)
![React Router](https://img.shields.io/badge/React%20Router-7-CA4245?style=flat-square&logo=reactrouter&logoColor=white)
![axios](https://img.shields.io/badge/axios-5A29E4?style=flat-square&logo=axios&logoColor=white)

- **React 19** + **Vite 7**
- **React Router 7** (SPA 라우팅)
- **axios** (도메인별 `api/*.js` + 공통 인스턴스/인터셉터)
- 도메인별 커스텀 훅(`hooks/`) 으로 서버 상태 · 로컬 저장(즐겨찾기 · 최근 검색) 관리

### Infra

![Docker](https://img.shields.io/badge/Docker%20Compose-2496ED?style=flat-square&logo=docker&logoColor=white)
![nginx](https://img.shields.io/badge/nginx-009639?style=flat-square&logo=nginx&logoColor=white)
![GitHub Actions](https://img.shields.io/badge/GitHub%20Actions-2088FF?style=flat-square&logo=githubactions&logoColor=white)
![GHCR](https://img.shields.io/badge/GHCR-181717?style=flat-square&logo=github&logoColor=white)
![Trivy](https://img.shields.io/badge/Trivy-1904DA?style=flat-square&logo=trivy&logoColor=white)
![Let's Encrypt](https://img.shields.io/badge/Let's%20Encrypt-003A70?style=flat-square&logo=letsencrypt&logoColor=white)
![Prometheus](https://img.shields.io/badge/Prometheus-E6522C?style=flat-square&logo=prometheus&logoColor=white)
![Grafana](https://img.shields.io/badge/Grafana-F46800?style=flat-square&logo=grafana&logoColor=white)
![Loki](https://img.shields.io/badge/Loki-F5A800?style=flat-square&logo=grafana&logoColor=white)

- **Docker Compose** (base = MySQL + Redis, dev/prod override 분리)
- **nginx** 앱 입구 리버스 프록시 (`/api` → 백엔드, 그 외 → 프론트 SPA, 속도 제한 · 보안 헤더)
- **GitHub Actions** CI/CD → **GHCR**(GitHub Container Registry) 비공개 이미지
- **arm64 네이티브 빌드**(GitHub-hosted ARM 러너 — 서버 aarch64 와 동일 아키텍처)
- **Trivy** 이미지 취약점 스캔
- **HTTPS** — 같은 서버의 여러 앱이 함께 쓰는 공용 입구(별도 저장소 `server-infra`)의 **Caddy** 가 80/443 과 Let's Encrypt 인증서를 맡고, 도메인별로 각 앱의 입구로 넘깁니다
- **Prometheus + Grafana + Loki** 관측성(별도 오버레이로 얹었다 뗐다 — 아래 [모니터링](#모니터링-관측성) 참고)

---

## 아키텍처

```
                         ┌─────────────────────────────────────────┐
   Browser  ──HTTPS──►   │  Caddy (server-infra, :80/:443, TLS)     │
                         │   kdagg.kozow.com → nginx                │
                         └───────────────────┬─────────────────────┘
                                             │ edge 망 (HTTP)
                         ┌───────────────────▼─────────────────────┐
                         │  nginx (앱 입구, 호스트 포트 없음)        │
                         │   /api/*  → backend                      │
                         │   /*      → frontend (정적 SPA)          │
                         └───────────┬───────────────┬─────────────┘
                                     │               │
                         ┌───────────▼──────┐   ┌────▼──────────────┐
                         │ backend (:8080)  │   │ frontend (nginx)  │
                         │ Spring Boot      │   │ React + Vite 빌드 │
                         └───┬────┬────┬────┘   └───────────────────┘
                             │    │    │
                 ┌───────────┘    │    └──────────────┐
                 ▼                ▼                    ▼
         ┌──────────────┐  ┌────────────┐    ┌──────────────────┐
         │  MySQL 8.4   │  │  Redis 8   │    │  Riot Games API  │
         │  (JPA/Flyway)│  │ 캐시 + 큐  │    │ (kr / asia)      │
         └──────────────┘  └────────────┘    └──────────────────┘
```

### 계층 구조 (backend)
의존 방향은 항상 안쪽을 향합니다 — `Controller → Service → Domain / Repository → Entity`.

```
com.recordsite.backend
├── controller   REST 엔드포인트 (@RestController)
├── service      흐름 제어(조율) + Riot API 클라이언트(Riot*Client) + 스케줄러/워커
├── domain       순수 도메인 모델 (LadderScore, ParticipantBuildOrder)
├── entity       JPA 엔티티 (Summoner, Match, Participant, Champion, ...)
├── repository   Spring Data JPA + QueryDSL Custom
├── dto          요청/응답 record DTO
├── config       캐시 · 레이트리미터 · 초기 데이터 로더
├── exception    도메인 커스텀 예외
└── support      보조 유틸(비밀번호 인코더 등)
```

---

## 핵심 설계

### 1. 비동기 전적 갱신 작업 큐 (Redis)
"전적 갱신"은 최근 매치 최대 20개 × (매치 상세 + 타임라인)으로 **수십 번의 Riot API 호출이 순차로** 일어나
동기로 처리하면 10~30초간 HTTP 요청이 블로킹됩니다. 이를 다음 구조로 개선했습니다.

1. `POST /api/matches/refresh` → Lua 스크립트로 중복 확인·락·큐 등록을 한 번에 처리하고 **즉시 `jobId` 응답**
2. 전용 워커가 `BLMOVE` 로 처리 목록에 원자적으로 이동 → 신규 매치만 증분 수집(동시 N개) → 진행률(`total`/`done`) 갱신
   - 기동 및 워커 루프 오류 후 중단된 작업을 최대 3회 처리 시작까지 복구한다.
3. 프론트가 `GET /api/matches/refresh-jobs/{jobId}` 를 2.5초 간격 폴링 → 완료 시 재조회

> 자세한 설계와 트레이드오프: [`docs/refresh-job-queue.md`](docs/refresh-job-queue.md)

### 2. 매치망 점진 크롤러
검색된 유저가 만난 동료 `puuid` 를 백그라운드로 따라가며 매치 데이터를 누적합니다.
일일 처리량 상한 · 확장 깊이를 설정으로 제한해 폭주를 방지합니다.

### 3. 공유 레이트 리미터
개발용 키 한도(20 req/s, 100 req/2분)보다 살짝 낮게(18 req/s, 95 req/2분) 잡아 429 여유를 확보하며,
모든 Riot 호출(갱신 · 크롤러 · 랭킹)이 **하나의 예산을 공유**합니다.
사용자 요청은 Riot 호출당 리미터 및 429 재시도 대기를 5초로 제한하며, 필요한 대기가 상한을 넘거나 재시도를 소진하면 503을 반환합니다.
application 한도 429는 Retry-After 동안 모든 Riot 호출에 정지를 공유하며, method·service·헤더 없는 429는 해당 호출만 대기합니다.

### 4. 랭킹 스냅샷 스케줄러
실시간이 아닌 주기적(기본 1시간) 스냅샷으로 상위 티어 사다리를 적재해 이름 해소 호출량을 제한합니다.

### 5. Redis 캐시
무거운 집계 · 정적 데이터 응답을 캐싱해 응답 지연과 DB 부하를 줄입니다.
- 티어표 캐시가 빈 순간 요청이 몰려도 한 요청만 집계하고 나머지는 그 결과를 받습니다.
- [티어표 집계 성능 측정과 재검토 기준](docs/champion-tier-list-performance.md)

---

## 프로젝트 구조

```
record site/
├── backend/                Spring Boot 애플리케이션
│   ├── src/main/java/com/recordsite/backend/
│   ├── src/main/resources/
│   │   ├── application.yaml
│   │   └── db/migration/    Flyway 마이그레이션 (V1__init_schema.sql ...)
│   └── build.gradle
├── frontend/               React + Vite SPA
│   ├── src/{api,components,pages,hooks,constants}/
│   ├── public/cdn/          번들된 Data Dragon 정적 에셋
│   └── package.json
├── nginx/                   앱 입구 nginx 설정(Caddy 뒤, http)
├── scripts/
│   └── deploy.sh            서버 배포 스크립트(.env.enc 복호화 · digest 고정 · IOC 게이트 · DB 백업 · health 검증 · 자동 롤백)
├── monitoring/              Prometheus · Grafana · Loki · Alloy 설정
├── mysql/initdb/            최소권한 DB 계정 생성 스크립트
├── proxy/                   아웃바운드 허용목록 프록시(squid) 설정
├── docs/                    설계 · 운영 문서
├── docker-compose*.yml      base + dev/prod/ghcr override + 보안·관측 오버레이
└── .github/workflows/       ci.yml (빌드·푸시) / cd.yml (배포)
```

---

## 로컬 개발 환경

### 사전 준비
- JDK 21, Node.js 20.19+ (Vite 7 요구 사항)
- Docker / Docker Compose
- **Riot API 개발 키** ([Riot Developer Portal](https://developer.riotgames.com/))

### 1) 인프라 기동 (MySQL + Redis)
개발 모드는 인프라만 컨테이너로 띄우고 호스트 포트를 엽니다(MySQL `3307`, Redis `6379`).

```bash
docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d
```

### 2) 백엔드 실행
`backend/.env` 를 만들고(아래 [환경 변수](#환경-변수) 참고) IDE 또는 CLI 로 실행합니다.

```bash
cd backend
./gradlew bootRun      # → http://localhost:8080
```
> `application.yaml` 기본값이 `localhost:3307`(DB) / `localhost:6379`(Redis) 라 추가 설정 없이 위 인프라에 붙습니다.
> Redis 없이 돌리려면 `SPRING_CACHE_TYPE=none` 으로 캐시를 끌 수 있습니다.

### 3) 프론트엔드 실행
```bash
cd frontend
npm install
npm run dragon:download   # (최초 1회) Data Dragon 정적 에셋 다운로드
npm run dev               # → http://localhost:5173 ( /api 는 :8080 으로 프록시)
```

---

## 환경 변수

루트 `.env`(운영) 또는 `backend/.env`(개발)에 아래 값을 둡니다. `.env.example` 참고.

| 변수 | 설명 | 기본값 |
|------|------|--------|
| `RIOT_API_KEY` | Riot API 키 (**필수**) | — |
| `DB_PASSWORD` | MySQL root 비밀번호 (**필수** — 기본값 폴백 없음) | — |
| `DB_HOST` / `DB_PORT` | DB 호스트/포트 | `localhost` / `3307` |
| `REDIS_HOST` / `REDIS_PORT` | Redis 호스트/포트 | `localhost` / `6379` |
| `SPRING_CACHE_TYPE` | 캐시 타입 (`redis` / `none`) | `redis` |
| `REDIS_PASSWORD` | Redis `requirepass` (**운영 필수**) | 빈 값(dev 무인증) |
| `DB_APP_USER` / `DB_APP_PASSWORD` | 런타임 앱 계정(DML 전용). 운영 필수 | `root` / `DB_PASSWORD` |
| `DB_MIGRATE_USER` / `DB_MIGRATE_PASSWORD` | Flyway 마이그레이션 계정(DDL 가능). 운영 필수 | 앱 계정으로 폴백 |
| `TIP_ACTOR_SALT` | 팁 추천·신고 IP 해시 솔트 (**운영 필수**, 바꾸면 기존 이력과 매칭이 끊김) | 기동 시 임시 생성(dev) |
| `ALERT_WEBHOOK_URL` | 워치독·경보 릴레이가 쓰는 Discord 웹훅. 없으면 알림이 서버 안 로그에만 남는다 | 없음 |
| `GRAFANA_ADMIN_PASSWORD` | Grafana **최초** 관리자 비밀번호. grafana-data 볼륨을 새로 만들 때만 쓰이고, 이후 비밀번호는 Grafana UI 에서 관리된다 | `admin` |

운영은 최소권한을 위해 DB 계정을 둘로 나눕니다 — 런타임(`loldb_app`)은 DML 만, 스키마 변경(`loldb_migrate`)만 DDL.
개발은 변수를 비워두면 예전처럼 `root` 로 폴백해 추가 설정 없이 동작합니다.

> 평문 시크릿(`.env`)은 git 에 커밋하지 않습니다. 운영 값은 SOPS+age 로 암호화한 `.env.enc` 로 커밋하고,
> 배포 때 서버가 자기 키로 복호화해 `.env` 를 만듭니다(복호화 키는 서버와 비밀번호 관리자에만 있고 CI 에는 없습니다).
> 그래서 운영 값을 바꿀 때는 서버 `.env` 가 아니라 `.env.enc` 를 고쳐 커밋합니다 — 서버에서 고친 값은 다음 배포가 덮어씁니다.

---

## 데이터베이스 마이그레이션 (Flyway)

스키마는 Hibernate 가 아닌 **Flyway 마이그레이션으로만** 관리합니다(`ddl-auto: validate`).
엔티티 · 컬럼 추가 시 아래 형식으로 파일을 만들면 앱 기동 시 Flyway 가 자동 실행합니다.

```
src/main/resources/db/migration/V{yyyyMMddHHmmss}__{설명}.sql
```

운영 DB 에 직접 DDL 을 실행하지 않으며, 엔티티 변경과 마이그레이션 파일은 같은 커밋에 포함합니다.

---

## 주요 API

모든 엔드포인트는 `/api` 프리픽스를 사용합니다.

| 메서드 | 경로 | 설명 |
|--------|------|------|
| `GET`  | `/api/summoners?...` · `/api/summoners/search` | 소환사 조회 · 검색 |
| `GET`  | `/api/matches?puuid=` | 매치 목록 |
| `GET`  | `/api/matches/{matchId}/summary` · `/{matchId}/timeline` | 매치 상세 · 타임라인 |
| `POST` | `/api/matches/refresh` | 전적 갱신 요청(작업 큐 등록) |
| `GET`  | `/api/matches/refresh-jobs/{jobId}` | 갱신 진행률 폴링 |
| `GET`  | `/api/live-game?puuid=` | 실시간 인게임 정보 |
| `GET`  | `/api/league` | 리그(랭크) 정보 |
| `GET`  | `/api/champion-mastery?puuid=` | 챔피언 숙련도 |
| `GET`  | `/api/champion-stats/tier-list` · `/{championId}/detail` | 챔피언 티어리스트 · 상세 |
| `GET`  | `/api/champion-rotation` | 무료 로테이션 |
| `GET`/`POST`/`PUT`/`DELETE` | `/api/champion-tips` (+ `/vote`, `/report`) | 챔피언 팁 CRUD · 추천 · 신고 |
| `GET`  | `/api/ranking` | 상위 티어 랭킹 |
| `GET`  | `/api/champions?name=` · `/api/items` · `/api/runePaths` | 정적 데이터 |

---

## CI/CD & 배포

**CI** — PR 과 `main` 모두 백엔드 테스트·프론트 lint(eslint) → arm64 네이티브 이미지 빌드 → Trivy 스캔(수정 가능한 CRITICAL 이면 실패)까지 돕니다.
스캔을 통과한 이미지만 `main` 에서 GHCR 에 푸시합니다(이미지 태그 = commit SHA + `latest`).

**CD** — CI 성공 시 이어서 서버로 SSH 자동 배포합니다. 배포할 이미지는 CI 가 정합니다 — CI 가 스캔을 통과시켜
push 한 직후 레지스트리 digest 를 `image-digests` 아티팩트로 남기고, CD 는 그 digest 만 서버에 넘깁니다(태그로 pull 하지 않습니다).
`scripts/deploy.sh` 가 다음 안전장치를 수행합니다.

1. GHCR 로그인(단기 토큰) 후 **CI 가 넘긴 digest 로 pull** — 스캔한 그 이미지 그대로 배포(태그 덮어쓰기 무력화)
2. **IOC 스캔 게이트** — 크립토마이너/C2 지표 검사, 발견 시 배포 차단
3. **DB 백업**(mysqldump, 최근 10개 보관)
4. 롤백용 현재 이미지 기록 → digest 고정으로 배포(서버 재빌드 없음)
5. **배포 후 검증**(백엔드 `/actuator/health` UP → nginx 를 거친 첫 화면과 팁 조회 API), 계속 실패하면 **자동 롤백**(되돌려도 배포는 실패로 끝남)

수동 재배포는 `workflow_dispatch` 를 입력 없이 실행합니다(main 의 최근 성공 CI 를 쓰며, 그 커밋이 main HEAD 와 같아야 합니다).
과거 릴리스로 롤백할 때는 `ci_run_id` 에 그 릴리스의 CI 실행 ID 를 넣습니다. 아티팩트 보존 기간(기본 90일)이 지난 릴리스는
revert 커밋으로 되돌립니다.

### 운영 스택 기동 (참고)
```bash
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
```

> nginx 는 호스트 포트를 열지 않고 `server-infra` 가 만드는 `edge` 망으로만 요청을 받습니다.
> 서버에 `server-infra` 가 먼저 떠 있어야 운영 스택이 기동됩니다.

---

## 모니터링 (관측성)

배포한 서비스가 잘 돌고 있는지 눈으로 확인하려고 **Prometheus + Grafana + Loki** 를 붙여봤습니다.
기존 스택은 건드리지 않도록 별도 오버레이(`docker-compose.monitoring.yml`)로 분리해서, 필요할 때만 얹었다 뗐다 할 수 있게 했습니다.

- **메트릭** — 백엔드가 Micrometer 로 `/actuator/prometheus` 에 지표를 내보내고 Prometheus 가 주기적으로 수집합니다.
- **로그** — 앱은 stdout 에 로그만 찍고, Alloy 가 도커의 json-file 로그를 읽어 Loki 로 보냅니다(앱 코드는 로그 전송을 몰라도 되도록 분리했습니다). Alloy 는 도커 소켓을 쓰지 않습니다 — 소켓이 붙은 컨테이너는 뚫리면 호스트 장악으로 이어지기 때문입니다.
- **대시보드** — 프로비저닝으로 부팅 시 자동 로드됩니다. 요청량 · 에러율 · 응답시간(p50/p95/p99), JVM 힙 · GC · 스레드, HikariCP 커넥션 풀, Riot API 호출 지연 · 429, 팁 투표 동시성(중복 차단)을 한 화면에 모았습니다.
- **알림 규칙**(`monitoring/prometheus/alerts.yml`) — 5xx 에러율 · p99 지연 · 힙 사용률 · DB 커넥션 대기 · Riot 429 · 백엔드 다운을 Prometheus 규칙으로 감시합니다.

Prometheus · Grafana · Loki 는 전부 `127.0.0.1` 루프백으로만 열어 외부에는 노출하지 않았고, 원격에서 볼 때는 SSH 터널로 붙습니다.

```bash
# 기존 스택 위에 모니터링만 얹기
docker compose -f docker-compose.yml -f docker-compose.prod.yml -f docker-compose.monitoring.yml \
  up -d --no-deps prometheus grafana loki alloy
```

---

## 라이선스

이 저장소의 라이선스는 [`LICENSE`](LICENSE) 를 참고하세요.
League of Legends 및 관련 자산은 Riot Games, Inc. 의 자산입니다. 본 프로젝트는 비공식 팬 프로젝트입니다.
