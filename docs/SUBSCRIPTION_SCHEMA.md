# SUBSCRIPTION_SCHEMA.md — Схема подписки (обезличенная)

Зафиксировано по реальной подписке (Этап 0) без сохранения секретных данных.

## 1. HTTP-заголовки
- `Content-Type: text/plain; charset=utf-8`
- `subscription-userinfo: upload=<bytes>; download=<bytes>; total=<bytes>; expire=<unix_ts>`
- `profile-title: base64:<utf8_base64>`
- `profile-update-interval: <hours>`

## 2. Формат тела
Base64-строка (поддержка URL-safe символов `-`/`_` и отсутствующего padding `=`), после декодирования — список URI построчно (238 строк в эталоне).

## 3. Протоколы и наборы query-параметров

### `vless://`
1. **VLESS + Reality (TCP + Vision):**
   `encryption, flow, type, headerType, security, fp, pbk, sid, sni`
2. **VLESS + TLS (gRPC):**
   `encryption, type, serviceName, mode, security, fp, sni, pcs`
   `encryption, type, serviceName, mode, security, fp, allowInsecure, sni`

> Обратить внимание на `pcs` (`pinnedPeerCertSha256`) и `allowInsecure` при конвертации в Xray JSON.

### `hysteria2://`
1. `sni, alpn, obfs, obfs-password, insecure`
2. `sni, obfs, obfs-password, insecure`

> Для `hysteria2://` требуется модуль `Hysteria 2` (Этап 5) либо поддержка через `Hysteria2Engine`.
