# CORE_API.md — Контракт нативных библиотек (`arm64-v8a`)

> Единственный источник правды для вызовов нативных библиотек в проекте NullSpace.  
> Все сигнатуры сняты напрямую через `javap -p` с `classes.jar` внутри `.aar` и сверены с исходниками соответствующих тегов.

---

## 1. Зафиксированные версии и файлы в `app/libs/`

| Компонент | Версия | Источник | Файл в проекте | `jni/arm64-v8a/` |
|---|---|---|---|---|
| `XTLS/libXray` | `v26.11.9` | `https://github.com/XTLS/libXray/releases/download/v26.11.9/libxray-android.zip` | `app/libs/libXray.aar` | `jni/arm64-v8a/libgojni.so` |
| `heiher/hev-socks5-tunnel` | `2.21.0` | `https://github.com/heiher/hev-socks5-tunnel/releases/download/2.21.0/hev-socks5-tunnel.aar` | `app/libs/hev-socks5-tunnel.aar` | `jni/arm64-v8a/libhev-socks5-tunnel.so` |

> При сборке APK в `app/build.gradle.kts` задаётся `ndk { abiFilters += "arm64-v8a" }`, поэтому в итоговый APK попадают только `.so` из `arm64-v8a`.

---

## 2. `libXray.aar` (`XTLS/libXray v26.11.9`)

### 2.1. Инициализация `go.Seq`
```java
public class go.Seq {
  public static void setContext(android.content.Context);
  public static void touch();
}
```
Вызывать `go.Seq.setContext(applicationContext)` до первого обращения к `libXray.LibXray`.

### 2.2. Точка входа `libXray.LibXray`
```java
public abstract class libXray.LibXray {
  public static final long LibXrayAPIVersion; // 3L
  public static void touch();
  public static native java.lang.String invoke(java.lang.String);
  public static native void registerDialerController(libXray.DialerController);
  public static native void registerListenerController(libXray.DialerController);
  public static native void registerProcessFinder(libXray.ProcessFinder, long);
  public static native void resetDNS();
  public static native void setDNS(libXray.DialerController, java.lang.String) throws java.lang.Exception;
}
```

### 2.3. Колбэки защиты сокетов и поиска процесса
```java
public interface libXray.DialerController {
  public abstract boolean protectFd(long);
}

public interface libXray.ProcessFinder {
  public abstract long findProcessByConnection(
      java.lang.String, // network
      java.lang.String, // srcIP
      long,             // srcPort
      java.lang.String, // destIP
      long              // destPort
  );
}
```
- `setDNS(controller, server)`: `server` должен быть endpoint вида `"8.8.8.8:53"` или `"[2001:4860:4860::8888]:53"`.

### 2.4. Контракт `LibXray.invoke(requestJSON: String): String`

Единый JSON-конверт запроса (`invoke_model.go`, `LibXrayAPIVersion = 3`, лимит 16 MiB):
```json
{
  "apiVersion": 3,
  "method": "<method>",
  "payload": { ... }
}
```

Единый JSON-конверт ответа (`invoke.go`):
```json
{
  "success": true,
  "data": { ... },
  "error": ""
}
```
При ошибке: `"success": false`, `"data": null`, `"error": "<текст ошибки>"`.

Поддерживаемые значения `method` и их `payload` / `data`:

| `method` | `payload` | `data` при `success: true` |
|---|---|---|
| `"xrayVersion"` | опущен / `{}` | `{"version": "26.x.x"}` |
| `"getXrayState"` | опущен / `{}` | `{"running": true\|false}` |
| `"testXray"` | `{"xrayJson": "<json string>"}` | `{}` |
| `"runXray"` | `{"xrayJson": "<json string>"}` | `{}` |
| `"stopXray"` | опущен / `{}` | `{}` |
| `"getFreePorts"` | `{"count": 1, "excludePorts": []}` | `{"ports": [12345]}` |
| `"decodeSubscriptionText"` | `{"text": "...", "age": {"secretKey": "..."}}` (`age` опционален) | `{"text": "..."}` |
| `"convertShareLinksToXrayJson"` | `{"text": "...", "age": {"secretKey": "..."}}` | объект Xray JSON |
| `"convertXrayJsonToShareLinks"` | `{"xrayJson": "..."}` | `{"links": "..."}` |
| `"pingBatch"` | `{"configs": [{"xrayJson": "...", "outboundTag": "..."}], "timeout": 5, "url": "..."}` | `{"results": [{"success": true, "delay": 123, "error": ""}]}` |
| `"countGeoData"` | `{"name": "...", "geoType": "...", "datDir": "..."}` | объект счётчика |
| `"generateAgeKeyPair"` | `{"keyType": "x25519"\|"hybrid"}` | `{"secretKey": "...", "publicKey": "..."}` |

---

В [libXray v26.11.9](https://github.com/XTLS/libXray/blob/v26.11.9/xray/ping_batch.go)
`pingBatch` принимает до пяти конфигураций, проверяет их параллельно
и возвращает результаты в порядке входного массива. NullSpace сверяет
размер массива. При ошибке пакета или некорректном ответе выполняются
одиночные проверки в том же порядке. Вызовы выполняются в процессе
интерфейса, где отсутствует активный экземпляр Xray от VPN-службы.

## 3. `hev-socks5-tunnel.aar` (`heiher/hev-socks5-tunnel 2.21.0`)

### 3.1. Точка входа `hev.htproxy.TProxyService`
```java
public final class hev.htproxy.TProxyService {
  private hev.htproxy.TProxyService();
  public static native boolean TProxyStartService(java.lang.String, int);
  public static native boolean TProxyStopService();
  public static native boolean TProxyIsRunning();
  public static native long[] TProxyGetStats();
}
```
- `TProxyStartService(configPath, tunFd)`: запускает туннель в фоновом потоке, принимая путь к YAML-файлу конфигурации и `fd` открытого `ParcelFileDescriptor` (`tun0`).
- `TProxyStopService()`: останавливает туннель и дожидается завершения рабочего потока.
- `TProxyIsRunning()`: возвращает `true`, если туннель активен.
- `TProxyGetStats()`: возвращает массив статистики `[txPackets, txBytes, rxPackets, rxBytes]`.

### 3.2. YAML-конфигурация (`conf/main.yml`) для Android VPN
```yaml
tunnel:
  name: tun0
  mtu: 1240
  multi-queue: false
  ipv4: 198.18.0.1

socks5:
  port: 10808
  address: 127.0.0.1
  udp: 'udp'

misc:
  task-stack-size: 81920
  log-level: warn
```
> Обязательно `socks5.udp: 'udp'` и совпадающий с `VpnService.Builder.setMtu(...)` параметр `tunnel.mtu` (по умолчанию `1240`).

---

## 4. `libhysteria2.so` (`HyNetworks/hysteria app/v2.14.1`, `arm64-v8a`)

- **Расположение в проекте:** `app/src/main/jniLibs/arm64-v8a/libhysteria2.so` (упаковывается в `applicationInfo.nativeLibraryDir` при `useLegacyPackaging = true` и `android:extractNativeLibs="true"`).
- **Запуск клиента:**
  `libhysteria2.so -c <config.json> --disable-update-check client`
- **Проверка версии:**
  `libhysteria2.so version`
- **JSON-конфигурация клиента:**
```json
{
  "server": "host:port",
  "auth": "password",
  "obfs": {
    "type": "salamander",
    "salamander": {
      "password": "..."
    }
  },
  "tls": {
    "sni": "example.com",
    "insecure": false,
    "pinSHA256": "..."
  },
  "lazy": true,
  "socks5": {
    "listen": "127.0.0.1:10808",
    "disableUDP": false
  }
}
```
