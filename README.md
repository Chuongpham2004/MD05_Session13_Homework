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
