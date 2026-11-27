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
   ([application.yaml](src/main/resources/application.yaml)):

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
