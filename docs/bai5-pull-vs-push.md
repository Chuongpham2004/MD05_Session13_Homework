# Bài 5: Cơ chế Pull của Prometheus và Push của đối thủ

> **Câu hỏi của chuyên gia:** "Prometheus đi gõ cửa (Pull) từng service. Nếu có 1000 microservice
> liên tục bật tắt (auto-scaling) thì Prometheus làm sao biết ai sinh ra mà gõ cửa? Sao không để
> service tự gửi (Push) lên một server trung tâm?"

## Tóm tắt câu trả lời

1. **Pull giúp Backend nhẹ gánh.** Service chỉ giữ vài con số trong RAM và trả lời khi được hỏi.
   Server giám sát có chết thì service **không hề biết và không bị ảnh hưởng**. Bên quyết định
   nhịp độ là Prometheus, nên nó không bao giờ bị "dội bom" bởi 1000 service cùng lúc.
2. **Prometheus không cần service báo danh.** Nó hỏi nơi **vốn đã biết** service nào đang chạy:
   Kubernetes API, Consul, Eureka, DNS, AWS EC2... Đó là **Service Discovery**. Bài demo đã
   chứng minh: scale từ 3 lên 6 bản sao, Prometheus tự phát hiện mà không sửa một dòng cấu hình.
3. **Push vẫn cần, nhưng cho đúng chỗ.** Với job chạy vài giây rồi tắt (cronjob, batch), Prometheus
   không kịp cào. Khi đó job **push kết quả lên Pushgateway** trước khi thoát, và Prometheus cào
   Pushgateway như bình thường.

---

## 1. Hai mô hình là gì?

```
          PULL (Prometheus)                         PUSH (Datadog, CloudWatch, Telegraf→InfluxDB)

  ┌────────────┐  GET /metrics mỗi 15s            ┌──────────┐ ┌──────────┐ ┌──────────┐
  │ Prometheus │ ───────────┬──────────┐          │Service A │ │Service B │ │Service C │
  └────────────┘            ▼          ▼          └────┬─────┘ └────┬─────┘ └────┬─────┘
        ▲            ┌──────────┐ ┌──────────┐         │ POST       │ POST       │ POST
        │ hỏi danh   │Service A │ │Service B │         ▼            ▼            ▼
        │ sách target└──────────┘ └──────────┘    ┌────────────────────────────────────┐
  ┌─────┴──────────────┐                          │   Collector / Server trung tâm     │
  │ Service Discovery  │                          │   (phải nhận MỌI thứ gửi tới)      │
  │ (K8s API, Consul)  │                          └────────────────────────────────────┘
  └────────────────────┘
   Prometheus CHỦ ĐỘNG quyết định cào ai, lúc nào    Service CHỦ ĐỘNG gửi, server phải chịu
```

Lưu ý: các hệ "Push" thực tế thường **lai**. Datadog Agent hay Telegraf thường **pull** số liệu ở
máy cục bộ (đọc `/proc`, gọi endpoint OpenMetrics) rồi mới **push** lên server trung tâm. Tranh
luận thật sự là: **ai giữ quyền điều khiển luồng dữ liệu, và server trung tâm có bị phụ thuộc vào
hành vi của client hay không.**

---

## 2. Luận điểm 1: Pull giúp Backend ít bị áp lực

### 2.1. Khi server trung tâm gặp sự cố

| Tình huống | Mô hình Push | Mô hình Pull |
|---|---|---|
| Server giám sát **chết** | Mỗi service phải xử lý lỗi gửi: retry, buffer vào RAM/đĩa, hoặc vứt dữ liệu. Retry tốn CPU, buffer có thể làm đầy RAM. Thread gửi bị treo nếu cấu hình timeout sai. | Service **không biết gì cả**. Endpoint `/metrics` vẫn ngồi chờ. Không retry, không buffer, không treo. |
| Server giám sát **chậm** | Request gửi metric bị chờ lâu, chiếm kết nối và thread của app. | Không ảnh hưởng, app chỉ trả lời khi được gọi. |
| Server giám sát **sống lại** | 1000 service cùng **xả buffer** một lúc: hiện tượng *thundering herd*, server vừa dậy lại bị đánh sập lần nữa. | Prometheus tiếp tục cào theo nhịp `scrape_interval` như chưa có chuyện gì. |
| **Lỗi cấu hình** ở một service (gửi quá nhiều) | Một service lỗi có thể làm nghẽn server chung, ảnh hưởng mọi service khác. | Prometheus tự giới hạn bằng `sample_limit`, `scrape_timeout`, `body_size_limit`. Target vượt giới hạn chỉ bị bỏ qua lần cào đó. |

**Điểm mấu chốt: ai kiểm soát tải?**
- **Push**: tải của server = tổng ý muốn của N client. Server **không từ chối được** những gì
  client muốn gửi, chỉ có thể nhận hoặc làm rơi dữ liệu.
- **Pull**: tải của server = số target × tần suất **do chính server chọn**. Muốn giảm tải thì
  tăng `scrape_interval`. Đây là cơ chế **backpressure tự nhiên**.

### 2.2. Chi phí phía service gần như bằng 0

Với Spring Boot + Micrometer (Bài 2), app chỉ **cộng số vào biến trong RAM**, ví dụ
`http_server_requests_seconds_count += 1`. Không mở kết nối mạng, không có thread nền gửi dữ
liệu. Chỉ khi Prometheus gọi `/actuator/prometheus` thì app mới định dạng các con số ra text.

### 2.3. Bỏ lỡ một lần cào không làm mất dữ liệu

Metric dạng **counter** chỉ tăng dần (tổng số request từ lúc khởi động). Nếu một lần cào bị lỡ,
lần sau giá trị vẫn đúng và `rate()` tính lại được tốc độ. Mất một lần cào chỉ làm **giảm độ
mịn** của biểu đồ, **không làm sai số liệu**.

Ngược lại, nhiều hệ Push gửi **delta** ("trong 10s qua có 37 request"). Mất một gói tin là mất
vĩnh viễn 37 request đó.

### 2.4. "Im lặng" có nghĩa rõ ràng

| | Push | Pull |
|---|---|---|
| Không nhận được dữ liệu từ service X nghĩa là gì? | Không rõ: service chết? mạng lỗi? hay chỉ là không có request nào? | Rõ ràng: Prometheus **biết nó cần cào X** (qua Service Discovery). Cào không được thì `up{instance="X"} = 0`. |
| Phát hiện service chết | Phải tự cấu hình "heartbeat" và cảnh báo khi thiếu dữ liệu | **Miễn phí**: metric `up` có sẵn cho mọi target, cảnh báo bằng `up == 0` |

### 2.5. Dễ debug

Muốn xem service đang báo gì: mở trình duyệt, `curl http://service:8080/actuator/prometheus`.
Với Push, phải bắt gói tin hoặc vào server trung tâm tra cứu.

---

## 3. Luận điểm 2: Bài toán Auto-scaling, giải bằng Service Discovery

### 3.1. Ý tưởng

Câu hỏi "Prometheus làm sao biết service nào mới bật?" dựa trên giả định sai là Prometheus phải
**tự đi tìm**. Thực tế, trong hệ thống auto-scaling **luôn có sẵn một "sổ hộ khẩu"** ghi danh sách
service đang chạy. Không có nó thì chính Load Balancer cũng không biết chia request cho ai.
Prometheus chỉ cần **đọc cùng cuốn sổ đó**.

```
  Auto-scaler bật Pod mới ──► Kubernetes API (sổ hộ khẩu) ◄── watch ── Prometheus
                                     │                                    │
                                     │ pod-xyz: 10.0.3.17:8080            │ thêm target mới
                                     ▼                                    ▼
                              Load Balancer / Service          GET 10.0.3.17:8080/metrics
```

Service **không cần biết Prometheus tồn tại**, không cần đăng ký thêm ở đâu.

### 3.2. Các cơ chế Service Discovery có sẵn

| Môi trường | Cấu hình trong `prometheus.yml` | Prometheus hỏi ai |
|---|---|---|
| Kubernetes | `kubernetes_sd_configs` | Kubernetes API Server (danh sách Pod, Service, Endpoint) |
| Spring Cloud | `eureka_sd_configs` | Eureka Server (nơi các service Spring Boot tự đăng ký) |
| HashiCorp | `consul_sd_configs` | Consul catalog |
| AWS / Azure / GCP | `ec2_sd_configs`, `azure_sd_configs`, `gce_sd_configs` | API của nhà cung cấp cloud |
| Docker / Swarm | `docker_sd_configs`, `dockerswarm_sd_configs` | Docker Engine API |
| DNS | `dns_sd_configs` | Bản ghi DNS A/SRV |
| Tự viết | `file_sd_configs`, `http_sd_configs` | File JSON/YAML hoặc một HTTP endpoint do mình tự viết |

Ví dụ với **Kubernetes**: chỉ cào các Pod có gắn annotation `prometheus.io/scrape: "true"`.

```yaml
scrape_configs:
  - job_name: 'kubernetes-pods'
    kubernetes_sd_configs:
      - role: pod
    relabel_configs:
      # Chỉ giữ Pod có annotation prometheus.io/scrape=true
      - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_scrape]
        action: keep
        regex: 'true'
      # Lấy metrics_path từ annotation prometheus.io/path (vd /actuator/prometheus)
      - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_path]
        target_label: __metrics_path__
        regex: (.+)
      # Gắn thêm tên app và namespace làm label
      - source_labels: [__meta_kubernetes_pod_label_app]
        target_label: app
      - source_labels: [__meta_kubernetes_namespace]
        target_label: namespace
```

Ví dụ với **Eureka** (hệ sinh thái Spring Cloud):

```yaml
scrape_configs:
  - job_name: 'eureka-services'
    metrics_path: '/actuator/prometheus'
    eureka_sd_configs:
      - server: 'http://eureka-server:8761/eureka'
        refresh_interval: 30s
```

Ở cả hai ví dụ, `relabel_configs` biến **metadata** (tên app, namespace, phiên bản) thành
**label**. Nhờ vậy khi có 1000 Pod, ta vẫn lọc được `{app="order-service", namespace="prod"}`.

### 3.3. Demo thực tế: tự phát hiện khi scale

Thư mục [`bai5-demo/`](../bai5-demo) dùng `dns_sd_configs`: Prometheus hỏi Docker DNS
"tên `ecommerce-api` ứng với những IP nào?" mỗi 10 giây. Cấu hình không có IP nào được ghi cứng.

```yaml
  - job_name: 'ecommerce-api'
    metrics_path: '/actuator/prometheus'
    dns_sd_configs:
      - names: ['ecommerce-api']
        type: 'A'
        port: 8080
        refresh_interval: 10s
```

| Thao tác | Target trên Prometheus | Có sửa `prometheus.yml` không? |
|---|---|---|
| `--scale ecommerce-api=3` | 3 target UP (`172.23.0.3`, `.5`, `.6`) | Không |
| `--scale ecommerce-api=6` | **Tự thêm** 3 target mới sau ~23s (gồm ~15s để JVM khởi động) | Không |
| `--scale ecommerce-api=2` | **Tự xóa** 4 target cũ sau ~7s | Không |

Trên Kubernetes, `kubernetes_sd_configs` dùng cơ chế **watch** (K8s API chủ động báo khi có thay
đổi), nên còn nhanh hơn DNS.

### 3.4. Với 1000 service, một Prometheus có chịu nổi không?

- Một lần cào chỉ là một HTTP GET trả về text, rất nhẹ. Một Prometheus có thể xử lý **hàng
  nghìn target và hàng triệu time series**, tùy cấu hình máy.
- Khi vượt ngưỡng, Pull cũng **mở rộng ngang được**:
  - **Sharding**: chia target cho nhiều Prometheus bằng `hashmod` trong `relabel_configs`.
  - **Federation**: Prometheus cấp trên cào bản tổng hợp từ Prometheus cấp dưới.
  - **Lưu trữ dài hạn và tập trung**: Thanos, Grafana Mimir, Cortex qua `remote_write`.

---

## 4. Luận điểm 3: Khi nào bắt buộc phải dùng Push (Pushgateway)?

### 4.1. Bài toán: job sống ngắn hơn chu kỳ cào

```
Thời gian:  0s          15s          30s          45s
Prometheus: ▼ cào       ▼ cào        ▼ cào        ▼ cào
Cronjob:        [chạy 3s]                                  ← sinh ra rồi tắt GIỮA 2 lần cào
                 ▲ endpoint /metrics chỉ tồn tại 3 giây → Prometheus KHÔNG BAO GIỜ thấy
```

Các ví dụ: cronjob backup DB lúc 2 giờ sáng, job gửi email hằng loạt, script migrate dữ liệu, job
CI/CD, tác vụ ETL. Kết quả của chúng (chạy thành công không, mất bao lâu, xử lý bao nhiêu bản ghi)
rất quan trọng nhưng **Pull không bắt được**.

### 4.2. Giải pháp: Pushgateway

```
  Cronjob (chạy 3s) ── POST trước khi thoát ──► Pushgateway (luôn chạy, giữ giá trị cuối)
                                                       ▲
                                                       │ GET /metrics mỗi 15s (vẫn là PULL)
                                                  Prometheus
```

Pushgateway là một **"hộp thư"** chạy lâu dài: job ngắn hạn bỏ thư vào, Prometheus đến lấy theo
lịch như mọi target khác. **Kiến trúc Pull vẫn được giữ nguyên.**

Demo [`bai5-demo/backup-job.sh`](../bai5-demo/backup-job.sh) mô phỏng cronjob backup chạy 3 giây:

```sh
cat <<METRICS | curl --data-binary @- "$PUSHGATEWAY/metrics/job/db_backup/instance/db01"
backup_duration_seconds 3
backup_last_success_timestamp_seconds 1795835354
backup_size_bytes 52428800
METRICS
```

Kết quả trên Prometheus sau khi job **đã tắt**:

| Metric | Labels | Giá trị |
|---|---|---|
| `backup_duration_seconds` | `job="db_backup", instance="db01"` | `3` |
| `backup_last_success_timestamp_seconds` | `job="db_backup", instance="db01"` | `1795835354` |
| `backup_size_bytes` | `job="db_backup", instance="db01"` | `52428800` |
| `push_time_seconds` (Pushgateway tự thêm) | `job="db_backup", instance="db01"` | thời điểm push |

Job cào Pushgateway cần có `honor_labels: true`. Nếu không, Prometheus sẽ ghi đè label thành
`job="pushgateway"` và mất thông tin job nào đã gửi.

Cảnh báo "backup quá 24 giờ chưa chạy thành công":

```promql
time() - backup_last_success_timestamp_seconds{job="db_backup"} > 86400
```

### 4.3. Không lạm dụng Pushgateway

| Hạn chế | Hậu quả |
|---|---|
| Metric **không tự hết hạn** | Job đã bị xóa từ lâu nhưng Pushgateway vẫn trả về giá trị cuối, nhìn như vẫn đang chạy. Phải tự xóa bằng `DELETE /metrics/job/<tên>` |
| **Mất metric `up`** | `up` chỉ cho biết Pushgateway còn sống, không cho biết từng job. Phải dùng `push_time_seconds` hoặc timestamp tự ghi |
| **Điểm nghẽn duy nhất** | Nếu 1000 service lâu dài đều push vào một Pushgateway, ta quay lại đúng nhược điểm của mô hình Push |

**Quy tắc:** Pushgateway chỉ dành cho **job ngắn hạn ở mức service** (mỗi loại job một nhóm
metric). Không dùng để biến service chạy lâu dài thành mô hình Push.

### 4.4. Các trường hợp Push hợp lý khác

| Tình huống | Giải pháp |
|---|---|
| Service nằm sau NAT/firewall, Prometheus không gọi vào được (thiết bị IoT, máy ở chi nhánh) | Chạy Prometheus ở chế độ **Agent** tại chỗ, cào nội bộ rồi `remote_write` (push) về trung tâm |
| Hệ thống đã dùng OpenTelemetry | Prometheus 3.x nhận được dữ liệu OTLP push (`--web.enable-otlp-receiver`) |
| Sự kiện rời rạc (log, trace, audit) | Không phải metric, nên dùng Loki, Tempo, ELK, vốn là hệ Push |

---

## 5. Bảng so sánh điểm mạnh và điểm yếu

| Tiêu chí | Pull (Prometheus) | Push (Datadog, CloudWatch, Telegraf→InfluxDB) |
|---|---|---|
| **Ai kiểm soát tải** | ✅ Server giám sát (qua `scrape_interval`, `sample_limit`) | ❌ Client. Server phải nhận những gì được gửi |
| **Ảnh hưởng tới app khi server giám sát chết** | ✅ Không ảnh hưởng | ❌ Retry, buffer, có thể treo thread hoặc đầy RAM |
| **Khi server sống lại** | ✅ Cào tiếp như bình thường | ❌ Nguy cơ thundering herd |
| **Phát hiện service chết** | ✅ Có sẵn metric `up` | ⚠️ Phải tự làm heartbeat, "không có dữ liệu" mang nghĩa mơ hồ |
| **Bỏ lỡ dữ liệu** | ✅ Counter tích lũy, lỡ 1 lần cào chỉ giảm độ mịn | ⚠️ Nếu gửi delta, mất gói tin là mất dữ liệu |
| **Debug** | ✅ `curl /metrics` là thấy ngay | ⚠️ Phải tra cứu ở server trung tâm |
| **Cấu hình app** | ✅ App không cần biết địa chỉ server giám sát | ❌ Mọi app phải cấu hình địa chỉ và API key của collector |
| **Phát hiện service mới (auto-scaling)** | ⚠️ Cần Service Discovery (có sẵn cho K8s, Consul, Eureka, cloud) | ✅ Service tự gửi, không cần discovery |
| **Job ngắn hạn (cronjob, batch)** | ❌ Không cào kịp, cần Pushgateway | ✅ Gửi xong rồi tắt |
| **Mạng: NAT, firewall** | ❌ Server phải gọi vào được từng target | ✅ Chỉ cần kết nối đi ra |
| **Độ chính xác thời gian** | ⚠️ Độ phân giải bằng `scrape_interval` (vd 15s) | ✅ Gửi được từng sự kiện với timestamp riêng |
| **Biết danh sách "nên có"** | ✅ Biết target nào phải tồn tại, phát hiện được target mất tích | ❌ Chỉ biết ai đang gửi, không biết ai đáng lẽ phải gửi |
| **Mở rộng** | ⚠️ Sharding, federation, Thanos/Mimir | ⚠️ Phải scale cụm collector theo số client |
| **Chi phí** | ✅ Mã nguồn mở, tự host | ⚠️ SaaS thường tính tiền theo host hoặc theo số metric |

---

## 6. Thừa nhận điểm yếu của Pull và cách khắc phục

Một bản phản biện thuyết phục cần thẳng thắn về các điểm yếu:

| Điểm yếu | Cách khắc phục trong hệ Prometheus |
|---|---|
| Cần Service Discovery | Dùng ngay nguồn có sẵn (K8s API, Consul, Eureka), không phải xây thêm |
| Job ngắn hạn | Pushgateway, hoặc với Kubernetes Job thì dùng metric của `kube-state-metrics` |
| NAT, firewall | Prometheus Agent + `remote_write` |
| Pod sống ngắn hơn `scrape_interval` | Giảm `scrape_interval` cho job đó, hoặc coi nó là batch job và dùng Pushgateway |
| Một Prometheus có giới hạn | Sharding, federation, Thanos/Mimir |

---

## 7. Kết luận: trả lời chuyên gia trong cuộc họp

> "Thưa anh, Prometheus không cần đi tìm 1000 service. Hệ thống auto-scaling của chúng ta đã có
> sẵn sổ đăng ký là Kubernetes API (hoặc Eureka, Consul), vì Load Balancer cũng cần nó để chia
> request. Prometheus chỉ cần đọc cùng cuốn sổ đó: Pod mới bật lên là tự vào danh sách cào, Pod
> tắt là tự ra. Không service nào phải sửa code hay cấu hình. Nhóm em đã demo: scale từ 3 lên 6 bản
> sao, Prometheus tự phát hiện mà không sửa cấu hình.
>
> Ngược lại, nếu để 1000 service cùng push về một server trung tâm, server đó trở thành điểm yếu
> nhất: nó chậm thì 1000 service phải retry và buffer, nó chết rồi sống lại thì 1000 service cùng
> xả dữ liệu dồn ứ vào. Với Pull, Prometheus là bên quyết định nhịp độ, và nếu Prometheus chết thì
> ứng dụng bán hàng của chúng ta **không bị ảnh hưởng gì**. Đó là điều quan trọng nhất với một
> hệ thống E-commerce.
>
> Push không bị loại bỏ. Với cronjob chạy vài giây như backup DB, chúng ta dùng Pushgateway để job
> gửi kết quả trước khi tắt. Mỗi mô hình được dùng đúng chỗ của nó."

---

## Phụ lục: chạy lại demo

```bash
# Chạy cụm: 3 bản sao app + Pushgateway + Prometheus
docker compose -f bai5-demo/docker-compose.yml up -d --build --scale ecommerce-api=3

# Xem target: http://localhost:9090/targets

# Scale lên 6 bản sao, Prometheus tự phát hiện
docker compose -f bai5-demo/docker-compose.yml up -d --scale ecommerce-api=6 --no-recreate

# Chạy cronjob giả lập, push metric lên Pushgateway (dùng Git Bash/Linux/macOS)
sh bai5-demo/backup-job.sh
# Xem trên Prometheus: backup_duration_seconds, hoặc mở http://localhost:9091

# Tắt cụm
docker compose -f bai5-demo/docker-compose.yml down
```
