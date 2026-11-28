# Bài 1: Khắc phục lỗi Scrape Metrics (Prometheus + Spring Boot)

## 1. Tình huống

- Backend Spring Boot chạy **trực tiếp trên máy Host** ở `localhost:8080`.
- Prometheus chạy **trong Docker container**.
- Trang `localhost:9090/targets` báo `State: DOWN`, `Error: connection refused`.

File cấu hình cũ ([prometheus/prometheus-legacy.yml](prometheus/prometheus-legacy.yml)):

```yaml
scrape_configs:
  - job_name: 'backend'
    static_configs:
      - targets: ['localhost:8080']
```

## 2. Phân tích nguyên nhân

### Lỗi 1: `localhost` trong container trỏ về đâu?

Mỗi container có **network namespace riêng** (card mạng, IP, bảng định tuyến riêng).
Vì vậy `localhost` (127.0.0.1) **bên trong container Prometheus chính là container đó**,
không phải máy Host.

```
┌──────────────── Máy Host ────────────────┐
│  Spring Boot :8080                       │
│                                          │
│   ┌──── Container Prometheus ────┐       │
│   │ localhost:8080  ──► chính nó │ ✗     │  (không có gì ở cổng 8080 → connection refused)
│   │ host.docker.internal:8080 ───┼──► ✓  │  (đi ra máy Host → gặp Spring Boot)
│   └──────────────────────────────┘       │
└──────────────────────────────────────────┘
```

→ Prometheus gõ cửa cổng 8080 của chính container, không có ứng dụng nào lắng nghe
nên bị **connection refused**.

**Cách sửa:** thay `localhost` bằng một địa chỉ trỏ ra máy Host:

| Môi trường | Target dùng |
|---|---|
| Docker Desktop (Windows / macOS) | `host.docker.internal:8080` (có sẵn) |
| Docker trên Linux | `host.docker.internal:8080` + thêm `extra_hosts: "host.docker.internal:host-gateway"` |
| Prometheus và Backend trên VPS khác nhau | IP thật của VPS, vd `203.0.113.10:8080` |
| Cả hai cùng chạy trong Docker Compose | tên service, vd `backend:8080` |

### Lỗi 2 (bẫy): đường dẫn metrics

- Prometheus **mặc định** gọi `http://<target>/metrics`.
- Spring Boot **không có** `/metrics`. Metrics định dạng Prometheus nằm ở
  **`/actuator/prometheus`** (do Actuator + Micrometer cung cấp).

→ **Bắt buộc** khai báo `metrics_path: '/actuator/prometheus'`. Nếu chỉ sửa host mà
quên dòng này, target vẫn DOWN với lỗi `server returned HTTP status 404`.

### Lỗi 3 (thường gặp): ứng dụng chưa mở endpoint

Endpoint `/actuator/prometheus` chỉ tồn tại khi:

1. Có dependency `spring-boot-starter-actuator` và `micrometer-registry-prometheus`
   ([build.gradle](build.gradle)).
2. Endpoint được expose qua HTTP (mặc định Spring Boot chỉ expose `health`)
   ([application.yml](src/main/resources/application.yml)):

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus
```

## 3. Kết quả: file đã sửa

[prometheus/prometheus.yml](prometheus/prometheus.yml):

```yaml
global:
  scrape_interval: 15s

scrape_configs:
  - job_name: 'backend'
    metrics_path: '/actuator/prometheus'          # FIX 2
    static_configs:
      - targets: ['host.docker.internal:8080']    # FIX 1 (hoặc IP VPS thật)
        labels:
          app: 'ecommerce-backend'
```

## 4. Cách chạy và kiểm tra

```bash
# 1. Chạy Backend trên máy Host
./gradlew bootRun

# 2. Kiểm tra endpoint metrics
curl http://localhost:8080/actuator/prometheus

# 3. Chạy Prometheus bằng Docker
docker compose up -d
```

Mở `http://localhost:9090/targets` → job `backend` hiện **UP**.
Thử truy vấn tại `http://localhost:9090/graph`:

- `up{job="backend"}` → `1` nghĩa là scrape thành công
- `http_server_requests_seconds_count` → số request HTTP
- `jvm_memory_used_bytes` → bộ nhớ JVM

### Kết quả kiểm thử thực tế

| Cấu hình | Scrape URL | Trạng thái |
|---|---|---|
| Cũ | `http://localhost:8080/metrics` | **DOWN**: `dial tcp [::1]:8080: connect: connection refused` |
| Đã sửa | `http://host.docker.internal:8080/actuator/prometheus` | **UP** |

## 5. Tóm tắt kiến thức

- Prometheus dùng mô hình **pull**: nó chủ động gọi HTTP đến `scheme://target + metrics_path`
  theo chu kỳ `scrape_interval`.
- `job_name`: nhóm các target; `static_configs.targets`: danh sách `host:port`;
  `metrics_path`: đường dẫn (mặc định `/metrics`); `scheme`: `http`/`https`.
- Khi target DOWN, đọc kỹ thông báo lỗi:
  - `connection refused` → sai host/port, hoặc app chưa chạy (thường do `localhost` trong Docker)
  - `404` → sai `metrics_path` hoặc chưa expose endpoint
  - `context deadline exceeded` → firewall chặn / timeout

---

# Bài 2: Bật Radar cho Spring Boot (Actuator)

## 1. Tình huống

Dự án Backend chạy 2 năm nhưng không biết app dùng bao nhiêu CPU, Heap có sắp tràn không.
DevOps yêu cầu mở endpoint cho Prometheus lấy dữ liệu, **nhưng phải an toàn**.

## 2. Dependency cần thêm ([build.gradle](build.gradle))

```groovy
dependencies {
    implementation 'org.springframework.boot:spring-boot-starter-webmvc'   // web server
    implementation 'org.springframework.boot:spring-boot-starter-actuator' // các endpoint /actuator/**
    runtimeOnly    'io.micrometer:micrometer-registry-prometheus'          // xuất định dạng Prometheus
}
```

Không cần ghi version vì plugin `io.spring.dependency-management` tự chọn version tương thích
với Spring Boot.

### Vai trò của từng thành phần

```
Code / JVM / Tomcat ──► Micrometer (thu thập số liệu, "SLF4J của metrics")
                              │
                              ├── Actuator /actuator/metrics     → JSON  (cho người đọc)
                              └── micrometer-registry-prometheus
                                    → /actuator/prometheus       → text  (cho Prometheus)
```

- **Actuator**: cung cấp các endpoint giám sát (`health`, `info`, `metrics`...).
- **Micrometer**: thư viện đo đạc nằm sẵn trong Actuator, giống "SLF4J cho metrics", hỗ trợ
  nhiều hệ thống (Prometheus, Datadog, CloudWatch...).
- **micrometer-registry-prometheus**: "adapter" chuyển metrics sang định dạng text của Prometheus
  và tạo endpoint `/actuator/prometheus`.

## 3. Bẫy: thiếu `micrometer-registry-prometheus`

Kiểm thử thực tế khi chỉ có `spring-boot-starter-actuator`:

| Endpoint | Kết quả |
|---|---|
| `/actuator/prometheus` | **404**: endpoint không tồn tại |
| `/actuator/metrics` | 200, `Content-Type: application/vnd.spring-boot.actuator.v3+json` (**JSON**) |

Dữ liệu JSON có dạng:

```json
{"name":"process.cpu.usage","measurements":[{"statistic":"VALUE","value":0.0286}]}
```

Prometheus **không đọc được JSON**. Nó chỉ hiểu định dạng text (exposition format):

```
# HELP process_cpu_usage The "recent cpu usage" for the Java Virtual Machine process
# TYPE process_cpu_usage gauge
process_cpu_usage{application="MD05_Session13_Homework"} 0.0832
```

→ **Dependency còn thiếu là `io.micrometer:micrometer-registry-prometheus`.**
Thêm vào thì `/actuator/prometheus` trả về `Content-Type: text/plain;version=0.0.4`.

## 4. Cấu hình bảo mật ([application.yml](src/main/resources/application.yml))

```yaml
management:
  endpoints:
    access:
      default: none                 # khóa tất cả, chỉ mở cái cần (whitelist)
    web:
      exposure:
        include: health,info,prometheus,metrics
        exclude: shutdown,env,beans,configprops,heapdump,threaddump,loggers,mappings
  endpoint:
    health:
      access: read-only
      show-details: never
    info:
      access: read-only
    prometheus:
      access: read-only
    metrics:
      access: read-only
    shutdown:
      access: none
    env:
      access: none
```

### Hai lớp bảo vệ

1. **Access (bật/tắt endpoint)**: `access.default: none` tắt mọi endpoint, sau đó chỉ bật
   `read-only` cho những endpoint cần. (Spring Boot 3.4+ dùng `access`, thay cho
   `enabled-by-default` / `enabled: true` cũ.)
2. **Exposure (có cho truy cập qua HTTP không)**: `include` là danh sách được phép, `exclude` là
   danh sách bị chặn. **`exclude` luôn được ưu tiên hơn `include`**, nên kể cả có ai lỡ sửa
   thành `include: "*"` thì `env` và `shutdown` vẫn bị chặn.

### Vì sao các endpoint này nguy hiểm?

| Endpoint | Rủi ro |
|---|---|
| `/actuator/shutdown` | Chỉ cần 1 request `POST` là **tắt cả ứng dụng** (tấn công DoS) |
| `/actuator/env` | Lộ biến môi trường: mật khẩu DB, API key, secret |
| `/actuator/heapdump` | Tải về toàn bộ bộ nhớ JVM, có thể chứa token, mật khẩu người dùng |
| `/actuator/configprops`, `/beans`, `/mappings` | Lộ cấu trúc bên trong, giúp kẻ tấn công dò lỗ hổng |
| `/actuator/loggers` | Cho phép đổi log level lúc chạy, có thể làm ứng dụng ghi log quá nhiều |

## 5. Kết quả kiểm thử

| Request | HTTP status |
|---|---|
| `GET /actuator/health` | 200 |
| `GET /actuator/info` | 200 |
| `GET /actuator/prometheus` | 200 (text/plain) |
| `GET /actuator/metrics` | 200 |
| `GET /actuator/env` | **404** |
| `GET /actuator/beans` | **404** |
| `GET /actuator/heapdump` | **404** |
| `POST /actuator/shutdown` | **404** |

Các metrics trả lời câu hỏi của DevOps:

| Câu hỏi | Metric |
|---|---|
| App dùng bao nhiêu CPU? | `process_cpu_usage` (0 đến 1, vd 0.08 = 8%) |
| CPU cả máy? | `system_cpu_usage` |
| Heap đang dùng? | `jvm_memory_used_bytes{area="heap"}` |
| Heap tối đa? | `jvm_memory_max_bytes{area="heap"}` |
| Heap sắp tràn chưa? (PromQL) | `sum(jvm_memory_used_bytes{area="heap"}) / sum(jvm_memory_max_bytes{area="heap"})` |

## 6. Lưu ý khi lên production

- Có thể tách Actuator sang cổng riêng (`management.server.port: 8081`) và chỉ cho Prometheus
  truy cập cổng đó bằng firewall, không mở ra Internet.
- Nếu cần, bảo vệ thêm bằng Spring Security (Basic Auth) và khai báo `basic_auth` trong
  `prometheus.yml`.

---

# Bài 3: Khám sức khỏe máy chủ với Node Exporter

## 1. Tình huống

Actuator chỉ biết về **JVM** (Heap, thread, request). Nó không biết ổ cứng VPS sắp đầy hay RAM
của hệ điều hành bị tiến trình khác (MySQL, Nginx...) ăn hết.
→ Cần **Node Exporter**: exporter chính thức của Prometheus, đọc số liệu của **hệ điều hành Linux**.

| | Actuator (Bài 1, 2) | Node Exporter (Bài 3) |
|---|---|---|
| Theo dõi | Ứng dụng Java | Cả máy chủ |
| Ví dụ metric | `jvm_memory_used_bytes`, `http_server_requests_*` | `node_memory_*`, `node_filesystem_*`, `node_cpu_*` |
| Cổng / đường dẫn | `8080` / `/actuator/prometheus` | `9100` / `/metrics` |

## 2. Cấu hình `docker-compose.yml`

```yaml
  node-exporter:
    image: prom/node-exporter:v1.9.1
    container_name: node-exporter
    restart: unless-stopped
    pid: host
    volumes:
      - /proc:/host/proc:ro
      - /sys:/host/sys:ro
      - /:/rootfs:ro
    command:
      - '--path.procfs=/host/proc'
      - '--path.sysfs=/host/sys'
      - '--path.rootfs=/rootfs'
      - '--collector.filesystem.mount-points-exclude=^/(sys|proc|dev|host|etc|run|var/lib/docker/.+)($$|/)'
    expose:
      - "9100"          # chỉ mở trong mạng Docker, KHÔNG public
    networks:
      - monitoring
```

Xem file đầy đủ: [docker-compose.yml](docker-compose.yml).

## 3. Vì sao phải mount `/proc`, `/sys`, `/`?

Trên Linux, kernel "phơi" thông tin hệ thống ra dưới dạng **file ảo**. Node Exporter thực chất
chỉ **đọc các file này** rồi đổi sang định dạng Prometheus.

| Volume Host | Mount vào | Chứa gì | Ví dụ metric |
|---|---|---|---|
| `/proc` | `/host/proc:ro` | CPU, RAM, load, network, tiến trình (`/proc/meminfo`, `/proc/stat`, `/proc/loadavg`) | `node_memory_MemAvailable_bytes`, `node_cpu_seconds_total`, `node_load1` |
| `/sys` | `/host/sys:ro` | Phần cứng, thiết bị, disk I/O, nhiệt độ (`/sys/class`, `/sys/block`) | `node_disk_io_time_seconds_total`, `node_hwmon_temp_celsius` |
| `/` | `/rootfs:ro` | Toàn bộ hệ thống file của Host | `node_filesystem_avail_bytes`, `node_filesystem_size_bytes` |

**Nếu không mount**, Node Exporter đọc `/proc`, `/sys`, `/` **của chính container**:
- Ổ đĩa: chỉ thấy lớp `overlay` nhỏ của container, **không thấy ổ cứng thật** của VPS.
- Network: chỉ thấy card `eth0` ảo của container.
- Tiến trình: chỉ thấy tiến trình bên trong container.

→ Sếp hỏi "ổ cứng VPS đầy chưa?" mà nhìn số liệu container là **sai hoàn toàn**.

Các chi tiết khác:
- **`:ro` (read-only)**: container chỉ đọc, không thể ghi/xóa file hệ thống của Host. Đây là
  nguyên tắc **quyền tối thiểu**.
- **`--path.procfs/sysfs/rootfs`**: báo cho Node Exporter biết đọc ở `/host/...`, nếu không nó
  vẫn đọc mặc định `/proc` của container.
- **`pid: host`**: dùng chung không gian tiến trình với Host, thấy được tiến trình thật.
- **`mount-points-exclude`**: bỏ qua các mount ảo (`/proc`, `/sys`, layer của Docker) để số
  liệu ổ đĩa không bị trùng lặp. (`$$` là cách viết ký tự `$` trong docker-compose.)

## 4. Bổ sung `prometheus.yml`

```yaml
scrape_configs:
  - job_name: 'backend'          # Bài 1
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['host.docker.internal:8080']

  - job_name: 'node'             # Bài 3
    static_configs:
      - targets: ['node-exporter:9100']
        labels:
          server: 'vps-ecommerce'
```

- **Không cần `metrics_path`** vì Node Exporter dùng đúng đường dẫn mặc định `/metrics`
  (khác với Spring Boot ở Bài 1).
- Target là **tên service** `node-exporter`: hai container nằm chung mạng `monitoring`, Docker
  có DNS nội bộ để phân giải tên service ra IP container.
- Nếu Node Exporter cài trên VPS khác: `targets: ['<IP-VPS>:9100']`, có thể liệt kê nhiều máy.

## 5. Bẫy: cổng 9100 và rủi ro bảo mật

**Cổng mặc định của Node Exporter là `9100`.**

**Public cổng 9100 ra Internet mà không có mật khẩu là RỦI RO.** Bất kỳ ai cũng gọi được
`http://<IP-VPS>:9100/metrics` và đọc được:

| Thông tin bị lộ | Kẻ tấn công lợi dụng thế nào |
|---|---|
| Phiên bản kernel, OS (`node_uname_info`) | Tra cứu lỗ hổng (CVE) của đúng phiên bản đó |
| Hostname, card mạng, IP nội bộ | Dò sơ đồ mạng bên trong |
| Danh sách ổ đĩa, mount point | Biết cấu trúc hệ thống |
| CPU, RAM, tải theo thời gian thực | Biết lúc nào server yếu để tấn công DoS, đo hiệu quả tấn công |

Ngoài ra, gọi `/metrics` liên tục cũng tốn tài nguyên server (một dạng DoS nhẹ). Công cụ như
Shodan quét Internet hằng ngày để tìm các cổng 9100 đang mở.

### Cách phòng tránh (áp dụng trong bài)

1. **Không publish cổng** (bài này): dùng `expose` thay cho `ports`. Prometheus gọi qua mạng
   Docker nội bộ, bên ngoài không truy cập được.
2. Nếu cần truy cập từ máy Host: chỉ bind localhost, `ports: ["127.0.0.1:9100:9100"]`.
3. Nếu Prometheus ở máy khác: dùng **firewall** chỉ cho phép IP của Prometheus:
   `ufw allow from <IP-Prometheus> to any port 9100`.
4. Bật **Basic Auth + TLS** bằng `--web.config.file=/etc/node-exporter/web.yml`:
   ```yaml
   # web.yml (mật khẩu phải hash bằng bcrypt, vd: htpasswd -nbB admin <mật-khẩu>)
   basic_auth_users:
     prometheus: $2y$10$...
   ```
   và khai báo `basic_auth` (username, password) trong job `node` của `prometheus.yml`.

**Lưu ý Docker + UFW:** cổng khai báo bằng `ports:` của Docker **đi vòng qua UFW** (Docker tự
thêm luật iptables). Vì vậy chặn bằng `ufw deny 9100` là không đủ. Cách chắc chắn là không
publish cổng, hoặc chỉ bind `127.0.0.1`.

## 6. Kết quả kiểm thử

```bash
docker compose up -d
```

| Kiểm tra | Kết quả |
|---|---|
| Target `node` (`http://node-exporter:9100/metrics`) | **UP** |
| `curl localhost:9100/metrics` từ máy Host | **Không kết nối được** (không bị public) |
| `docker port node-exporter` | Rỗng (không publish cổng nào) |

Các câu truy vấn PromQL trả lời câu hỏi của sếp (gõ tại `http://localhost:9090/graph`):

| Câu hỏi | PromQL |
|---|---|
| Ổ cứng đã dùng bao nhiêu %? | `100 * (1 - node_filesystem_avail_bytes{fstype!~"tmpfs\|overlay"} / node_filesystem_size_bytes{fstype!~"tmpfs\|overlay"})` |
| RAM hệ điều hành còn trống bao nhiêu %? | `100 * node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes` |
| CPU cả máy đang dùng bao nhiêu %? | `100 - avg(rate(node_cpu_seconds_total{mode="idle"}[1m])) * 100` |
| Tải hệ thống? | `node_load1`, `node_load5`, `node_load15` |
| Máy chủ còn sống không? | `up{job="node"}` |

> Ghi chú: bài được chạy thử trên Docker Desktop (Windows). Ở đây "Host" mà Node Exporter thấy là
> máy ảo Linux (WSL2) của Docker Desktop, nên RAM đo được (~7.8 GB) là RAM cấp cho máy ảo đó.
> Khi chạy trên VPS Linux thật, số liệu là của chính VPS.

---

# Bài 4: Liên minh Docker Compose (Prometheus + App)

## 1. Tình huống

Đóng gói **cả Backend và Prometheus** vào chung một cụm Docker Compose. Hai bên nói chuyện qua
mạng nội bộ, **chỉ mở cổng 9090** cho Dev xem dashboard, cổng 8080 của app không lộ ra ngoài.

> Đề bài yêu cầu đúng 2 service nên `docker-compose.yml` ở bài này không còn Node Exporter.
> Phiên bản có Node Exporter vẫn còn nguyên ở tag [`bai3`](https://github.com/Chuongpham2004/MD05_Session13_Homework/tree/bai3).

```
                 Dev / Internet
                       │ :9090  (cổng DUY NHẤT được publish)
┌──────────────────────┼──────────── Máy Host ────────────────────────┐
│  ┌─── mạng md05_session13_homework_default (Compose tự tạo) ─────┐  │
│  │                    ▼                                          │  │
│  │   ┌──────────────────┐   ecommerce-api:8080   ┌─────────────┐ │  │
│  │   │   prometheus     │ ─────────────────────► │ ecommerce-  │ │  │
│  │   │     :9090        │  /actuator/prometheus  │ api :8080   │ │  │
│  │   └──────────────────┘                        └─────────────┘ │  │
│  │            ▲ bind mount (:ro)                  (không publish) │  │
│  └────────────┼──────────────────────────────────────────────────┘  │
│     ./prometheus/prometheus.yml                                     │
└─────────────────────────────────────────────────────────────────────┘
```

## 2. Đóng gói app thành image: [Dockerfile](Dockerfile)

Dùng **multi-stage build**:

| Stage | Image | Việc làm |
|---|---|---|
| `build` | `eclipse-temurin:17-jdk` | Chạy `./gradlew bootJar` để tạo file `.jar` |
| chạy thật | `eclipse-temurin:17-jre` | Chỉ copy file `.jar` sang. Không có JDK, Gradle, source code nên image nhẹ hơn và an toàn hơn |

Thêm vài điểm:
- Copy `build.gradle` và tải dependency **trước** khi copy `src`, để lần build sau chỉ sửa code
  thì Docker dùng lại cache, không phải tải lại thư viện.
- Chạy bằng user `spring`, **không chạy bằng root**.
- `-XX:MaxRAMPercentage=75.0`: JVM tính Heap theo giới hạn RAM của container.
- [.dockerignore](.dockerignore) loại bỏ `.git`, `build`, `.gradle` để build nhanh hơn.

## 3. File [docker-compose.yml](docker-compose.yml)

```yaml
services:
  ecommerce-api:
    build: .
    image: ecommerce-api:1.0
    container_name: ecommerce-api
    restart: unless-stopped
    expose:
      - "8080"                 # chỉ mở trong mạng nội bộ, KHÔNG có "ports"

  prometheus:
    image: prom/prometheus:v3.5.0
    container_name: prometheus
    restart: unless-stopped
    ports:
      - "9090:9090"            # cổng duy nhất mở ra ngoài
    volumes:
      - ./prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro   # BIND MOUNT
    command:
      - '--config.file=/etc/prometheus/prometheus.yml'
      - '--storage.tsdb.path=/prometheus'
      - '--web.enable-lifecycle'   # bật API /-/reload
    depends_on:
      - ecommerce-api
```

### `ports` và `expose` khác nhau thế nào?

| | `ports: "9090:9090"` | `expose: "8080"` |
|---|---|---|
| Container khác trong cùng mạng gọi được? | Có | Có |
| Máy Host / Internet gọi được? | **Có** | **Không** |
| Dùng cho | Prometheus (Dev cần xem) | ecommerce-api (chỉ Prometheus cần gọi) |

`expose` chủ yếu mang tính ghi chú: các container trong cùng mạng vốn đã gọi được nhau qua mọi
cổng. Điều quan trọng là **không khai báo `ports`** cho app.

### Docker Network mặc định

Không cần khai báo `networks`. Khi chạy `docker compose up`, Compose tự tạo mạng
`<tên-thư-mục>_default` (ở đây là `md05_session13_homework_default`) và cho mọi service tham gia.
Trong mạng này Docker có **DNS nội bộ**: tên service (`ecommerce-api`) tự được phân giải ra IP
của container. IP container có thể đổi mỗi lần chạy lại, nhưng tên service thì không.

## 4. File [prometheus/prometheus.yml](prometheus/prometheus.yml)

```yaml
scrape_configs:
  - job_name: 'prometheus'
    static_configs:
      - targets: ['localhost:9090']        # chính container Prometheus

  - job_name: 'ecommerce-api'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['ecommerce-api:8080']    # TÊN SERVICE + cổng BÊN TRONG container
```

So sánh cách chỉ địa chỉ app qua các bài:

| Bài | App chạy ở đâu | Target |
|---|---|---|
| Bài 1 | Máy Host | `host.docker.internal:8080` |
| Bài 4 | Container cùng cụm Compose | `ecommerce-api:8080` |

`localhost:9090` ở job `prometheus` là **đúng**, vì Prometheus đang tự gọi chính nó. Đây đúng là
bài học của Bài 1: `localhost` là chính container đang chạy.

## 5. Nạp file cấu hình từ Host vào container (Bind Mount)

Trong `docker-compose.yml`:

```yaml
    volumes:
      - ./prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro
```

Nếu chạy bằng lệnh `docker run`, không dùng Compose:

```bash
docker run -d --name prometheus -p 9090:9090 \
  -v "$(pwd)/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
  prom/prometheus:v3.5.0 \
  --config.file=/etc/prometheus/prometheus.yml --web.enable-lifecycle
```

- **Bind mount**: gắn một file/thư mục **có sẵn trên Host** vào container. Sửa ở Host thì
  container thấy ngay, vì cùng là một file. Khác với **named volume** (`prom_data:/prometheus`)
  do Docker tự quản lý, thường dùng để lưu dữ liệu.
- `:ro`: container chỉ được đọc file cấu hình, không ghi được.
- Không cần build lại image Prometheus khi đổi cấu hình, chỉ cần sửa file.

## 6. Bẫy: sửa `prometheus.yml` thì Prometheus có tự nhận không?

**Không.** Container **thấy** file mới ngay (nhờ bind mount), nhưng Prometheus chỉ **đọc file
cấu hình lúc khởi động** và giữ trong bộ nhớ. Phải báo cho nó đọc lại.

Kiểm thử thực tế (đổi `scrape_interval` từ `15s` thành `5s`):

| Bước | Kết quả |
|---|---|
| Sửa file trên Host | File trong container đã là `5s` |
| Đợi 20 giây, không làm gì | Prometheus **vẫn dùng `15s`** |
| `curl -X POST http://localhost:9090/-/reload` | HTTP 200, Prometheus chuyển sang `5s` |

### Các cách nạp lại cấu hình

| Cách | Lệnh | Ghi chú |
|---|---|---|
| **1. HTTP API (khuyên dùng)** | `curl -X POST http://localhost:9090/-/reload` | Phải bật `--web.enable-lifecycle` |
| 2. Gửi tín hiệu SIGHUP | `docker kill -s SIGHUP prometheus` | Không cần cờ lifecycle |
| 3. Restart container | `docker compose restart prometheus` | Prometheus tắt vài giây, không thu thập được dữ liệu trong lúc đó |

Trên Windows PowerShell: `Invoke-WebRequest -Method Post http://localhost:9090/-/reload`.

### Các bẫy phụ

1. **Quên `--web.enable-lifecycle`**: gọi `/-/reload` sẽ bị từ chối. Cờ này mặc định tắt vì
   nó bật cả `/-/quit` (tắt Prometheus). Vì vậy không nên public cổng 9090 ra Internet khi đã
   bật cờ này mà không có xác thực.
2. **Ghi đè `command` là mất tham số mặc định** của image. Phải khai báo lại
   `--config.file` và `--storage.tsdb.path`.
3. **File cấu hình bị lỗi**: reload trả về **HTTP 500** kèm thông báo lỗi, Prometheus **giữ
   nguyên cấu hình cũ** và vẫn chạy bình thường (đã kiểm thử). Nên kiểm tra trước khi reload:
   ```bash
   docker exec prometheus promtool check config /etc/prometheus/prometheus.yml
   ```
4. **Mount 1 file trên Linux**: Docker gắn theo inode của file. Một số trình soạn thảo
   (`vim`, `sed -i`...) lưu bằng cách tạo file mới (inode mới), khiến container **vẫn thấy file
   cũ**. Khi đó phải `docker compose restart prometheus`, hoặc mount cả thư mục
   (`./prometheus:/etc/prometheus:ro`). Trên Docker Desktop (Windows) không gặp lỗi này (đã
   thử `sed -i`, container vẫn thấy nội dung mới).

## 7. Cách chạy và kết quả kiểm thử

```bash
docker compose up -d --build        # build image app và chạy cả cụm
docker compose ps                   # xem trạng thái
docker compose down                 # tắt cụm
```

| Kiểm tra | Kết quả |
|---|---|
| Target `ecommerce-api` (`http://ecommerce-api:8080/actuator/prometheus`) | **UP** |
| Target `prometheus` (`http://localhost:9090/metrics`) | **UP** |
| `curl localhost:8080` từ máy Host | **Không kết nối được** (cổng không bị lộ) |
| `docker compose ps` | `ecommerce-api: 8080/tcp` (không publish), `prometheus: 0.0.0.0:9090->9090/tcp` |
| Từ container prometheus: `wget ecommerce-api:8080/actuator/health` | `{"status":"UP"}`, tên service phân giải đúng |
| User chạy app trong container | `spring` (không phải root) |

---

# Bài 5: Cơ chế Pull của Prometheus và Push của đối thủ

Bản phân tích đầy đủ: **[docs/bai5-pull-vs-push.md](docs/bai5-pull-vs-push.md)**

Tóm tắt:

1. **Pull giúp Backend nhẹ gánh**: service chỉ giữ số liệu trong RAM và trả lời khi được hỏi.
   Prometheus có chết thì app không bị ảnh hưởng. Prometheus tự quyết định nhịp cào nên không bị
   1000 service "dội bom" cùng lúc.
2. **Auto-scaling được giải bằng Service Discovery**: Prometheus đọc danh sách service từ
   Kubernetes API, Eureka, Consul, DNS... Demo: scale 3 → 6 → 2 bản sao, Prometheus tự thêm và
   xóa target, không sửa cấu hình.
3. **Push (Pushgateway) dành cho job ngắn hạn**: cronjob chạy 3 giây rồi tắt, Prometheus cào mỗi
   15 giây sẽ không kịp. Job push kết quả lên Pushgateway trước khi thoát.

Demo chạy được nằm trong thư mục [bai5-demo/](bai5-demo).
