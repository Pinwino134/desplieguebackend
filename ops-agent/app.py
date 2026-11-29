#!/usr/bin/env python3
"""
Arte Andino — Agente de Operaciones, Auto-Recuperación (Auto-Heal) y Backups Automáticos (DRP).
- Ejecuta respaldos automáticos de las 7 bases de datos PostgreSQL cada N horas (por defecto 3h).
- Vigila cada 5 segundos la salud de los contenedores permitidos mediante la API de Docker Engine.
- Auto-recupera contenedores que caen inesperadamente (ej. `docker kill`, ExitCode 137, crash OOM o unhealthy).
- Emite notificaciones en tiempo real para ADMINISTRADOR y GERENCIA (incluso si PostgreSQL está caído).
- Expone endpoints internos para reiniciar/levantar servicios, leer logs, crear backups y restaurar DRP en 1 clic.
"""

import gzip
import hashlib
import http.client
import json
import os
import re
import shutil
import socket
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from datetime import datetime, timezone, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DOCKER_SOCKET = os.environ.get("DOCKER_SOCKET", "/var/run/docker.sock")
BACKUP_DIR = os.environ.get("BACKUP_DIR", "/backups")
BACKUP_INTERVAL_HOURS = float(os.environ.get("BACKUP_INTERVAL_HOURS", "3"))
BACKUP_RETENTION_DAYS = int(os.environ.get("BACKUP_RETENTION_DAYS", "14"))
DB_HOST = os.environ.get("DB_HOST", "postgres")
DB_USER = os.environ.get("DB_USER", "postgres")
DB_PASSWORD = os.environ.get("DB_PASSWORD", "1234")
SERVICIOS_WEBHOOK_URL = os.environ.get(
    "SERVICIOS_WEBHOOK_URL",
    "http://serviciosservice:8097/api/v1/eventos"
)
PORT = int(os.environ.get("OPS_PORT", "8098"))

DATABASES = [
    "authdb",
    "productosdb",
    "ventasdb",
    "pagosdb",
    "logisticadb",
    "gerenciadb",
    "serviciosdb",
]

# Lista estricta de contenedores gestionados (nunca comandos arbitrarios)
MANAGED_CONTAINERS = [
    {"name": "postgres", "label": "Base de Datos PostgreSQL (7 BDs)", "critical": True, "canRestart": True},
    {"name": "apigateway", "label": "API Gateway (:8080)", "critical": True, "canRestart": True},
    {"name": "authservice", "label": "Autenticación y Usuarios (:8091)", "critical": True, "canRestart": True},
    {"name": "productosservice", "label": "Catálogo y Productos (:8095)", "critical": True, "canRestart": True},
    {"name": "ventasservice", "label": "Ventas y Pedidos (:8096)", "critical": True, "canRestart": True},
    {"name": "pagosservice", "label": "Pagos y Comprobantes (:8094)", "critical": True, "canRestart": True},
    {"name": "logisticaservice", "label": "Logística y Envíos (:8093)", "critical": False, "canRestart": True},
    {"name": "gerenciaservice", "label": "Gerencia, KPIs y Cambios (:8092)", "critical": False, "canRestart": True},
    {"name": "serviciosservice", "label": "Soporte ITIL y Continuidad (:8097)", "critical": True, "canRestart": False},
    {"name": "discoveryserver", "label": "Eureka Discovery (:8761)", "critical": True, "canRestart": True},
    {"name": "configserver", "label": "Config Server (:8888)", "critical": True, "canRestart": True},
]
ALLOWED_NAMES = {c["name"] for c in MANAGED_CONTAINERS}
CONTAINER_META = {c["name"]: c for c in MANAGED_CONTAINERS}

state_lock = threading.Lock()
backup_lock = threading.Lock()

auto_heal_enabled = os.environ.get("AUTO_HEAL_ENABLED", "true").lower() == "true"
notifications = []  # lista de dicts más recientes primero (máx 100)
notif_seq = 0
last_status = {}  # name -> {"up": bool, "downSince": float | None, "lastHealAt": float}
next_backup_at = None
last_backup_info = None


def now_iso():
    return datetime.now(timezone.utc).isoformat()


def add_notification(nivel, servicio, titulo, mensaje, rto_segundos=None, auto_recuperado=False):
    global notif_seq
    with state_lock:
        notif_seq += 1
        item = {
            "id": notif_seq,
            "nivel": nivel,  # CRITICA | ADVERTENCIA | RECUPERADO | INFO
            "servicio": servicio,
            "titulo": titulo,
            "mensaje": mensaje,
            "fecha": now_iso(),
            "leida": False,
            "rtoSegundos": rto_segundos,
            "autoRecuperado": auto_recuperado,
        }
        notifications.insert(0, item)
        if len(notifications) > 100:
            del notifications[100:]
    print(f"[NOTIF][{nivel}] {servicio}: {titulo} — {mensaje}")
    return item


def push_evento_itil(tipo, servicio, titulo, descripcion, metrica="container_up", valor="0", umbral="1"):
    """Registra el evento en serviciosservice de forma asíncrona (best-effort; no bloquea si BD está caída)."""
    def _send():
        try:
            payload = json.dumps({
                "tipo": tipo,
                "fuenteMonitoreo": "OPS_WATCHDOG",
                "servicioOrigen": servicio,
                "titulo": titulo[:145],
                "descripcion": descripcion[:1400],
                "metrica": metrica,
                "valorDetectado": str(valor),
                "umbral": str(umbral),
            }).encode("utf-8")
            req = urllib.request.Request(
                SERVICIOS_WEBHOOK_URL,
                data=payload,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=4):
                pass
        except Exception:
            # Si serviciosservice o postgres está caído, la notificación igual vive en memoria de ops-agent
            pass

    threading.Thread(target=_send, daemon=True).start()


# =====================================================================
# Cliente HTTP sobre Unix Socket para Docker Engine API
# =====================================================================
class UnixHTTPConnection(http.client.HTTPConnection):
    def __init__(self, socket_path, timeout=15):
        super().__init__("localhost", timeout=timeout)
        self.socket_path = socket_path

    def connect(self):
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(self.timeout)
        sock.connect(self.socket_path)
        self.sock = sock


def docker_request(method, path, timeout=20):
    conn = UnixHTTPConnection(DOCKER_SOCKET, timeout=timeout)
    try:
        conn.request(method, path, headers={"Host": "localhost"})
        resp = conn.getresponse()
        raw = resp.read()
        return resp.status, raw
    finally:
        conn.close()


def inspect_container(name):
    status, raw = docker_request("GET", f"/containers/{name}/json")
    if status != 200:
        return None
    return json.loads(raw.decode("utf-8", errors="replace"))


def start_or_restart_container(name, action="restart"):
    """Si está detenido usa /start; si está corriendo usa /restart."""
    info = inspect_container(name)
    if not info:
        raise RuntimeError(f"Contenedor '{name}' no encontrado en Docker.")
    running = info.get("State", {}).get("Running", False)
    if action == "start" or not running:
        status, raw = docker_request("POST", f"/containers/{name}/start", timeout=30)
        if status not in (204, 304):
            raise RuntimeError(f"No se pudo iniciar {name}: HTTP {status} {raw.decode('utf-8', 'ignore')}")
        return "started"
    else:
        status, raw = docker_request("POST", f"/containers/{name}/restart?t=10", timeout=40)
        if status != 204:
            raise RuntimeError(f"No se pudo reiniciar {name}: HTTP {status} {raw.decode('utf-8', 'ignore')}")
        return "restarted"


def get_container_logs(name, tail=80):
    status, raw = docker_request("GET", f"/containers/{name}/logs?stdout=1&stderr=1&timestamps=1&tail={tail}")
    if status != 200:
        raise RuntimeError(f"No se pudieron obtener logs de {name}: HTTP {status}")
    # Docker multiplexed stream header = 8 bytes por frame cuando tty=false
    lines = []
    pos = 0
    total = len(raw)
    if total >= 8 and raw[0] in (0, 1, 2) and raw[1:4] == b"\x00\x00\x00":
        while pos + 8 <= total:
            frame_len = int.from_bytes(raw[pos + 4:pos + 8], "big")
            pos += 8
            chunk = raw[pos:pos + frame_len]
            pos += frame_len
            lines.append(chunk.decode("utf-8", errors="replace"))
        text = "".join(lines)
    else:
        text = raw.decode("utf-8", errors="replace")
    return text.splitlines()[-tail:]


def build_services_snapshot():
    items = []
    for meta in MANAGED_CONTAINERS:
        name = meta["name"]
        try:
            info = inspect_container(name)
        except Exception:
            info = None

        if not info:
            items.append({
                "nombre": name,
                "etiqueta": meta["label"],
                "critico": meta["critical"],
                "puedeReiniciar": meta["canRestart"],
                "estado": "NO_ENCONTRADO",
                "salud": "unknown",
                "activo": False,
                "exitCode": None,
                "reinicios": 0,
                "iniciadoEn": None,
                "finalizadoEn": None,
            })
            continue

        st = info.get("State", {})
        running = bool(st.get("Running", False))
        raw_status = st.get("Status", "unknown")
        health = st.get("Health", {}).get("Status", "running" if running else "down")
        items.append({
            "nombre": name,
            "etiqueta": meta["label"],
            "critico": meta["critical"],
            "puedeReiniciar": meta["canRestart"],
            "estado": "UP" if running else "DOWN",
            "estadoDocker": raw_status,
            "salud": health,
            "activo": running,
            "exitCode": st.get("ExitCode"),
            "reinicios": info.get("RestartCount", 0),
            "iniciadoEn": st.get("StartedAt"),
            "finalizadoEn": st.get("FinishedAt") if not running else None,
        })
    return items


# =====================================================================
# Respaldos Automáticos (cada 3h) y Restauración DRP en 1 Clic
# =====================================================================
def pg_env():
    env = os.environ.copy()
    env["PGPASSWORD"] = DB_PASSWORD
    return env


def wait_for_postgres(timeout_seconds=45):
    deadline = time.time() + timeout_seconds
    while time.time() < deadline:
        res = subprocess.run(
            ["pg_isready", "-h", DB_HOST, "-U", DB_USER],
            env=pg_env(),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if res.returncode == 0:
            return True
        time.sleep(1.5)
    return False


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def prune_old_backups():
    cutoff = time.time() - (BACKUP_RETENTION_DAYS * 86400)
    if not os.path.isdir(BACKUP_DIR):
        return
    for entry in os.listdir(BACKUP_DIR):
        full = os.path.join(BACKUP_DIR, entry)
        if os.path.isdir(full) and re.match(r"^\d{8}_\d{6}$", entry):
            try:
                if os.path.getmtime(full) < cutoff:
                    shutil.rmtree(full, ignore_errors=True)
            except Exception:
                pass


def run_backup(trigger="MANUAL"):
    global last_backup_info
    with backup_lock:
        os.makedirs(BACKUP_DIR, exist_ok=True)
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        target_dir = os.path.join(BACKUP_DIR, ts)
        os.makedirs(target_dir, exist_ok=True)
        started = time.time()
        db_results = []
        total_bytes = 0

        if not wait_for_postgres(timeout_seconds=10):
            shutil.rmtree(target_dir, ignore_errors=True)
            raise RuntimeError("PostgreSQL no responde. Levanta el contenedor 'postgres' antes de generar un respaldo.")

        for db in DATABASES:
            out_file = os.path.join(target_dir, f"{db}_{ts}.sql.gz")
            res = subprocess.run(
                ["pg_dump", "-h", DB_HOST, "-U", DB_USER, db],
                env=pg_env(),
                capture_output=True,
            )
            if res.returncode != 0:
                shutil.rmtree(target_dir, ignore_errors=True)
                raise RuntimeError(f"Error respaldando {db}: {res.stderr.decode('utf-8', 'ignore').strip()}")
            with gzip.open(out_file, "wb") as gz_f:
                gz_f.write(res.stdout)
            size = os.path.getsize(out_file)
            digest = sha256_file(out_file)
            total_bytes += size
            db_results.append({
                "db": db,
                "archivo": os.path.basename(out_file),
                "bytes": size,
                "sha256": digest,
            })

        elapsed = round(time.time() - started, 2)
        manifest = {
            "timestamp": ts,
            "creadoEn": now_iso(),
            "origen": trigger,  # AUTO_3H | MANUAL
            "estado": "COMPLETADO",
            "duracionSegundos": elapsed,
            "totalBytes": total_bytes,
            "totalBases": len(db_results),
            "bases": db_results,
        }
        with open(os.path.join(target_dir, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f, indent=2, ensure_ascii=False)

        prune_old_backups()
        last_backup_info = manifest

        add_notification(
            "INFO",
            "postgres",
            f"Respaldo {'automático (3h)' if trigger == 'AUTO_3H' else 'manual'} completado",
            f"Backup {ts} de las 7 bases de datos ({round(total_bytes / 1024, 1)} KB) generado en {elapsed}s con verificación SHA-256.",
        )
        return manifest


def list_backups():
    os.makedirs(BACKUP_DIR, exist_ok=True)
    items = []
    for entry in sorted(os.listdir(BACKUP_DIR), reverse=True):
        full = os.path.join(BACKUP_DIR, entry)
        manifest_path = os.path.join(full, "manifest.json")
        if os.path.isdir(full) and os.path.isfile(manifest_path):
            try:
                with open(manifest_path, "r", encoding="utf-8") as f:
                    items.append(json.load(f))
            except Exception:
                pass
    return items


def restore_backup(timestamp):
    if not re.match(r"^\d{8}_\d{6}$", timestamp):
        raise ValueError("Timestamp de respaldo inválido.")
    target_dir = os.path.join(BACKUP_DIR, timestamp)
    manifest_path = os.path.join(target_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        raise FileNotFoundError(f"No existe el respaldo '{timestamp}'.")

    with backup_lock:
        started = time.time()
        postgres_was_down = False

        # Si PostgreSQL está caído, levantarlo automáticamente primero como parte del DRP
        pg_info = inspect_container("postgres")
        if not pg_info or not pg_info.get("State", {}).get("Running", False):
            postgres_was_down = True
            start_or_restart_container("postgres", action="start")
            if not wait_for_postgres(timeout_seconds=45):
                raise RuntimeError("Se intentó levantar PostgreSQL pero no respondió a tiempo.")
        elif not wait_for_postgres(timeout_seconds=15):
            raise RuntimeError("PostgreSQL está en ejecución pero no acepta conexiones.")

        restored = []
        for db in DATABASES:
            gz_path = os.path.join(target_dir, f"{db}_{timestamp}.sql.gz")
            if not os.path.isfile(gz_path):
                continue
            subprocess.run(
                ["psql", "-h", DB_HOST, "-U", DB_USER, "-d", "postgres", "-c", f"DROP DATABASE IF EXISTS {db} WITH (FORCE);"],
                env=pg_env(),
                check=True,
                capture_output=True,
            )
            subprocess.run(
                ["psql", "-h", DB_HOST, "-U", DB_USER, "-d", "postgres", "-c", f"CREATE DATABASE {db};"],
                env=pg_env(),
                check=True,
                capture_output=True,
            )
            with gzip.open(gz_path, "rb") as gz_f:
                sql_bytes = gz_f.read()
            res = subprocess.run(
                ["psql", "-h", DB_HOST, "-U", DB_USER, "-d", db],
                env=pg_env(),
                input=sql_bytes,
                capture_output=True,
            )
            if res.returncode != 0:
                raise RuntimeError(f"Error restaurando {db}: {res.stderr.decode('utf-8', 'ignore').strip()}")
            restored.append(db)

        elapsed = round(time.time() - started, 2)
        result = {
            "timestamp": timestamp,
            "basesRestauradas": restored,
            "totalBases": len(restored),
            "postgresLevantadoAutomaticamente": postgres_was_down,
            "rtoSegundos": elapsed,
            "rtoObjetivoSegundos": 1800,
            "cumpleRto": elapsed <= 1800,
            "restauradoEn": now_iso(),
        }
        add_notification(
            "RECUPERADO",
            "postgres",
            f"Restauración DRP completada (backup {timestamp})",
            f"Se restauraron {len(restored)} bases de datos en {elapsed}s (RTO objetivo <= 1800s)."
            + (" PostgreSQL fue levantado automáticamente antes de restaurar." if postgres_was_down else ""),
            rto_segundos=elapsed,
        )
        push_evento_itil(
            "INFORMATIVO",
            "postgres",
            f"DRP: Restauración de backup {timestamp} completada",
            f"Restauradas {len(restored)} bases de datos en {elapsed}s.",
            metrica="drp_rto_seconds",
            valor=elapsed,
            umbral="1800",
        )
        return result


# =====================================================================
# Hilos en segundo plano: Watchdog + Auto-Heal (cada 5s) y Backup (cada 3h)
# =====================================================================
def watchdog_loop():
    print(f"[WATCHDOG] Iniciado (auto_heal={auto_heal_enabled}, intervalo=5s)")
    # Esperar unos segundos al arranque inicial del stack
    time.sleep(8)
    while True:
        try:
            for meta in MANAGED_CONTAINERS:
                name = meta["name"]
                info = inspect_container(name)
                if not info:
                    continue
                st = info.get("State", {})
                running = bool(st.get("Running", False))
                exit_code = st.get("ExitCode", 0)
                health = st.get("Health", {}).get("Status", "")

                prev = last_status.get(name)
                now = time.time()

                # Detección de transición UP -> DOWN (o primera vez que aparece caído)
                if not running:
                    if prev is None or prev.get("up", True):
                        down_since = now
                        last_status[name] = {"up": False, "downSince": down_since, "lastHealAt": prev.get("lastHealAt", 0) if prev else 0}
                        es_crash = exit_code not in (0, 143)
                        if es_crash and auto_heal_enabled and meta["canRestart"]:
                            add_notification(
                                "CRITICA",
                                name,
                                f"Caída inesperada en {name} (exit {exit_code})",
                                f"{meta['label']} murió inesperadamente (SIGKILL/crash). Auto-Heal activado: reiniciando automáticamente...",
                            )
                            push_evento_itil(
                                "EXCEPCION",
                                name,
                                f"Caída inesperada (exit {exit_code}) en {name}",
                                f"Detectado por Ops Watchdog. Activando auto-recuperación automática.",
                            )
                            try:
                                start_or_restart_container(name, action="start")
                                last_status[name]["lastHealAt"] = time.time()
                            except Exception as heal_err:
                                add_notification(
                                    "CRITICA",
                                    name,
                                    f"Falló auto-recuperación de {name}",
                                    str(heal_err),
                                )
                        else:
                            add_notification(
                                "CRITICA",
                                name,
                                f"Servicio fuera de línea: {name}",
                                f"{meta['label']} está DETENIDO (exit {exit_code}). Revisa logs y usa la Consola de Recuperación para levantarlo.",
                            )
                            push_evento_itil(
                                "EXCEPCION",
                                name,
                                f"Servicio caído: {name}",
                                f"{meta['label']} detenido (exit {exit_code}). Requiere intervención desde Consola de Recuperación.",
                            )
                    else:
                        # Ya estaba caído; si fue crash (exit != 0, 143) y auto-heal está ON y pasaron >15s sin reintentar
                        es_crash = exit_code not in (0, 143)
                        if es_crash and auto_heal_enabled and meta["canRestart"] and (now - prev.get("lastHealAt", 0) > 20):
                            try:
                                start_or_restart_container(name, action="start")
                                prev["lastHealAt"] = now
                            except Exception:
                                pass

                # Detección de unhealthy persistente con Auto-Heal
                elif health == "unhealthy" and auto_heal_enabled and meta["canRestart"]:
                    last_heal = prev.get("lastHealAt", 0) if prev else 0
                    if now - last_heal > 60:
                        add_notification(
                            "ADVERTENCIA",
                            name,
                            f"Servicio unhealthy detectado: {name}",
                            f"{meta['label']} falló sus healthchecks. Auto-Heal reiniciándolo automáticamente.",
                        )
                        try:
                            start_or_restart_container(name, action="restart")
                            last_status[name] = {"up": True, "downSince": now, "lastHealAt": now}
                        except Exception:
                            pass
                else:
                    # Transición DOWN -> UP (recuperado!)
                    if prev is not None and not prev.get("up", True):
                        rto = round(now - (prev.get("downSince") or now), 1)
                        was_auto = (now - prev.get("lastHealAt", 0)) < 90
                        add_notification(
                            "RECUPERADO",
                            name,
                            f"Servicio restablecido: {name}",
                            f"{meta['label']} volvió a operar en {rto}s (RTO)."
                            + (" Recuperado automáticamente por Auto-Heal." if was_auto else " Recuperado por el equipo de operaciones."),
                            rto_segundos=rto,
                            auto_recuperado=was_auto,
                        )
                        push_evento_itil(
                            "INFORMATIVO",
                            name,
                            f"Servicio {name} recuperado (RTO {rto}s)",
                            f"Recuperación {'automática' if was_auto else 'manual'} completada en {rto}s.",
                            metrica="rto_seconds",
                            valor=rto,
                            umbral="60",
                        )
                    last_status[name] = {
                        "up": True,
                        "downSince": None,
                        "lastHealAt": prev.get("lastHealAt", 0) if prev else 0,
                    }
        except Exception as err:
            print(f"[WATCHDOG][WARN] {err}")
        time.sleep(5)


def backup_scheduler_loop():
    global next_backup_at, last_backup_info
    interval_sec = max(300, int(BACKUP_INTERVAL_HOURS * 3600))
    print(f"[BACKUP-SCHEDULER] Programado cada {BACKUP_INTERVAL_HOURS} horas ({interval_sec}s)")

    # Esperar a que Postgres esté listo al arranque
    time.sleep(20)
    existing = list_backups()
    if existing:
        last_backup_info = existing[0]
    else:
        try:
            run_backup(trigger="AUTO_3H")
        except Exception as err:
            print(f"[BACKUP-SCHEDULER][WARN] Backup inicial omitido: {err}")

    while True:
        next_dt = datetime.now(timezone.utc) + timedelta(seconds=interval_sec)
        next_backup_at = next_dt.isoformat()
        time.sleep(interval_sec)
        try:
            run_backup(trigger="AUTO_3H")
        except Exception as err:
            add_notification(
                "ADVERTENCIA",
                "postgres",
                "Fallo en respaldo automático programado",
                f"No se pudo completar el respaldo cada {BACKUP_INTERVAL_HOURS}h: {err}",
            )


# =====================================================================
# API HTTP interna (puerto 8098, solo red Docker)
# =====================================================================
class OpsHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        # Silenciar logs ruidosos de healthchecks/polling
        pass

    def send_json(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_json(self):
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        raw = self.rfile.read(length)
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        try:
            if path == "/ops/health":
                return self.send_json(200, {"status": "UP", "autoHeal": auto_heal_enabled})

            if path == "/ops/servicios":
                services = build_services_snapshot()
                caidos = [s["nombre"] for s in services if not s["activo"]]
                return self.send_json(200, {
                    "servicios": services,
                    "totalServicios": len(services),
                    "activos": len(services) - len(caidos),
                    "caidos": caidos,
                    "postgresCaido": "postgres" in caidos,
                    "autoHealActivo": auto_heal_enabled,
                    "intervaloBackupHoras": BACKUP_INTERVAL_HOURS,
                    "proximoBackup": next_backup_at,
                    "ultimoBackup": last_backup_info or (list_backups()[0] if list_backups() else None),
                    "actualizadoEn": now_iso(),
                })

            if path == "/ops/notificaciones":
                services = build_services_snapshot()
                caidos = [s["nombre"] for s in services if not s["activo"]]
                with state_lock:
                    no_leidas = sum(1 for n in notifications if not n["leida"])
                    lista = list(notifications[:40])
                return self.send_json(200, {
                    "notificaciones": lista,
                    "noLeidas": no_leidas,
                    "serviciosCaidos": caidos,
                    "postgresCaido": "postgres" in caidos,
                    "autoHealActivo": auto_heal_enabled,
                })

            if path == "/ops/backups":
                return self.send_json(200, {
                    "backups": list_backups(),
                    "intervaloHoras": BACKUP_INTERVAL_HOURS,
                    "retencionDias": BACKUP_RETENTION_DAYS,
                    "proximoBackup": next_backup_at,
                    "directorio": "./backups",
                })

            m_logs = re.match(r"^/ops/servicios/([a-z0-9_-]+)/logs$", path)
            if m_logs:
                name = m_logs.group(1)
                if name not in ALLOWED_NAMES:
                    return self.send_json(400, {"mensaje": "Servicio no permitido."})
                tail = min(200, max(10, int(qs.get("tail", ["80"])[0])))
                logs = get_container_logs(name, tail=tail)
                return self.send_json(200, {"servicio": name, "lineas": logs})

            return self.send_json(404, {"mensaje": "Ruta no encontrada en ops-agent."})
        except Exception as err:
            return self.send_json(500, {"mensaje": str(err)})

    def do_POST(self):
        global auto_heal_enabled
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        body = self.read_json()

        try:
            if path == "/ops/notificaciones/leer":
                notif_id = body.get("id")
                with state_lock:
                    for n in notifications:
                        if notif_id is None or n["id"] == notif_id:
                            n["leida"] = True
                return self.send_json(200, {"ok": True})

            if path == "/ops/auto-heal":
                auto_heal_enabled = bool(body.get("enabled", True))
                add_notification(
                    "INFO",
                    "ops-agent",
                    f"Auto-Heal {'activado' if auto_heal_enabled else 'pausado'}",
                    "La recuperación automática ante caídas inesperadas (crash / SIGKILL) fue "
                    + ("habilitada." if auto_heal_enabled else "pausada por el administrador."),
                )
                return self.send_json(200, {"autoHealActivo": auto_heal_enabled})

            if path == "/ops/backups":
                manifest = run_backup(trigger="MANUAL")
                return self.send_json(201, manifest)

            m_restore = re.match(r"^/ops/backups/(\d{8}_\d{6})/restore$", path)
            if m_restore:
                result = restore_backup(m_restore.group(1))
                return self.send_json(200, result)

            m_restart = re.match(r"^/ops/servicios/([a-z0-9_-]+)/reiniciar$", path)
            if m_restart:
                name = m_restart.group(1)
                if name not in ALLOWED_NAMES:
                    return self.send_json(400, {"mensaje": "Servicio no permitido."})
                if not CONTAINER_META[name]["canRestart"]:
                    return self.send_json(400, {"mensaje": f"No se puede reiniciar {name} desde la misma sesión."})
                started = time.time()
                action_done = start_or_restart_container(name, action="restart")
                elapsed = round(time.time() - started, 2)
                add_notification(
                    "RECUPERADO",
                    name,
                    f"Acción de recuperación aplicada en {name}",
                    f"El administrador ejecutó '{action_done}' sobre {CONTAINER_META[name]['label']} en {elapsed}s.",
                    rto_segundos=elapsed,
                )
                return self.send_json(200, {
                    "servicio": name,
                    "accion": action_done,
                    "duracionSegundos": elapsed,
                    "mensaje": f"Servicio {name} ({action_done}) correctamente.",
                })

            return self.send_json(404, {"mensaje": "Ruta POST no encontrada en ops-agent."})
        except FileNotFoundError as err:
            return self.send_json(404, {"mensaje": str(err)})
        except ValueError as err:
            return self.send_json(400, {"mensaje": str(err)})
        except Exception as err:
            return self.send_json(500, {"mensaje": str(err)})


if __name__ == "__main__":
    threading.Thread(target=watchdog_loop, daemon=True).start()
    threading.Thread(target=backup_scheduler_loop, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", PORT), OpsHandler)
    print(f"[OPS-AGENT] Escuchando en :{PORT} (Docker socket: {DOCKER_SOCKET})")
    server.serve_forever()
