package com.pinwino.microservices.serviciosservice.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Consola de Operaciones, Notificaciones de Caída en Tiempo Real,
 * Auto-Heal y Gestión de Respaldos Automáticos / Restauración DRP.
 *
 * Se comunica directamente con el sidecar interno ops-agent (sin depender de PostgreSQL),
 * permitiendo detectar y recuperar incluso caídas de la propia base de datos desde la interfaz.
 */
@RestController
@RequestMapping("/api/v1/operaciones")
public class OperacionesController {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Value("${ops.agent.url:http://ops-agent:8098}")
    private String opsAgentUrl;

    @GetMapping("/servicios")
    public ResponseEntity<String> estadoServicios() {
        return forwardGet("/ops/servicios", Duration.ofSeconds(15));
    }

    @GetMapping("/servicios/{nombre}/logs")
    public ResponseEntity<String> logsServicio(
            @PathVariable String nombre,
            @RequestParam(defaultValue = "80") int tail) {
        return forwardGet("/ops/servicios/" + nombre + "/logs?tail=" + tail, Duration.ofSeconds(15));
    }

    @PostMapping("/servicios/{nombre}/reiniciar")
    public ResponseEntity<String> reiniciarServicio(@PathVariable String nombre) {
        return forwardPost("/ops/servicios/" + nombre + "/reiniciar", "{}", Duration.ofSeconds(45));
    }

    @GetMapping("/notificaciones")
    public ResponseEntity<String> listarNotificaciones() {
        return forwardGet("/ops/notificaciones", Duration.ofSeconds(10));
    }

    @PostMapping("/notificaciones/leer")
    public ResponseEntity<String> marcarNotificacionesLeidas(@RequestBody(required = false) Map<String, Object> body) {
        String json = (body != null && body.get("id") != null)
                ? "{\"id\":" + body.get("id") + "}"
                : "{}";
        return forwardPost("/ops/notificaciones/leer", json, Duration.ofSeconds(10));
    }

    @PostMapping("/auto-heal")
    public ResponseEntity<String> configurarAutoHeal(@RequestBody Map<String, Object> body) {
        boolean enabled = body == null || !Boolean.FALSE.equals(body.get("enabled"));
        return forwardPost("/ops/auto-heal", "{\"enabled\":" + enabled + "}", Duration.ofSeconds(10));
    }

    @GetMapping("/backups")
    public ResponseEntity<String> listarBackups() {
        return forwardGet("/ops/backups", Duration.ofSeconds(15));
    }

    @PostMapping("/backups")
    public ResponseEntity<String> crearBackupManual() {
        return forwardPost("/ops/backups", "{}", Duration.ofSeconds(90));
    }

    @PostMapping("/backups/{timestamp}/restaurar")
    public ResponseEntity<String> restaurarBackup(@PathVariable String timestamp) {
        return forwardPost("/ops/backups/" + timestamp + "/restore", "{}", Duration.ofSeconds(120));
    }

    private ResponseEntity<String> forwardGet(String path, Duration timeout) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(opsAgentUrl + path))
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(resp.statusCode())
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(resp.body());
        } catch (Exception ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("{\"mensaje\":\"Agente de operaciones no disponible: " + escapar(ex.getMessage()) + "\"}");
        }
    }

    private ResponseEntity<String> forwardPost(String path, String jsonBody, Duration timeout) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(opsAgentUrl + path))
                    .timeout(timeout)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(resp.statusCode())
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(resp.body());
        } catch (Exception ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("{\"mensaje\":\"No se pudo ejecutar la operación en ops-agent: " + escapar(ex.getMessage()) + "\"}");
        }
    }

    private String escapar(String s) {
        return s == null ? "sin detalle" : s.replace("\\", "\\\\").replace("\"", "'");
    }
}
