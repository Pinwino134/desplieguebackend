package com.pinwino.microservices.serviciosservice.service;

import com.pinwino.microservices.serviciosservice.exception.BusinessException;
import com.pinwino.microservices.serviciosservice.model.EstadoSolicitud;
import com.pinwino.microservices.serviciosservice.model.Solicitud;
import com.pinwino.microservices.serviciosservice.model.TipoSolicitud;
import com.pinwino.microservices.serviciosservice.repository.SolicitudRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Integración real con Jira Cloud REST API v3 para Solicitudes de Servicio e Incidentes ITIL.
 * - Si JIRA_BASE_URL, JIRA_EMAIL y JIRA_API_TOKEN están configurados (por entorno o desde la UI),
 *   crea issues reales en Jira Cloud, agrega comentarios al escalar/resolver y transiciona estados.
 * - Si aún no hay credenciales configuradas, opera en modo simulación trazable (clave ART-SIM-*)
 *   para no interrumpir la operación ni las pruebas.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class JiraIntegrationService {

    private final SolicitudRepository solicitudRepository;
    private final RestClient restClient = RestClient.builder().build();

    @Value("${jira.base-url:}")
    private volatile String baseUrl;

    @Value("${jira.email:}")
    private volatile String email;

    @Value("${jira.api-token:}")
    private volatile String apiToken;

    @Value("${jira.project-key:ART}")
    private volatile String projectKey;

    @Value("${jira.issue-type:Task}")
    private volatile String defaultIssueType;

    public boolean estaConfigurado() {
        return !vacio(baseUrl) && !vacio(email) && !vacio(apiToken) && !vacio(projectKey);
    }

    public Map<String, Object> obtenerEstado() {
        long sincronizados = solicitudRepository.findAll().stream()
                .filter(s -> s.getJiraIssueKey() != null && !s.getJiraIssueKey().isBlank())
                .count();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("conectadoReal", estaConfigurado());
        res.put("modo", estaConfigurado() ? "JIRA_CLOUD_REAL" : "SIMULADO_LOCAL");
        res.put("baseUrl", limpiarUrl(baseUrl));
        res.put("email", email == null ? "" : email);
        res.put("projectKey", vacio(projectKey) ? "ART" : projectKey);
        res.put("issueType", vacio(defaultIssueType) ? "Task" : defaultIssueType);
        res.put("tokenConfigurado", !vacio(apiToken));
        res.put("ticketsSincronizados", sincronizados);
        return res;
    }

    public Map<String, Object> actualizarConfiguracion(
            String nuevoBaseUrl,
            String nuevoEmail,
            String nuevoApiToken,
            String nuevoProjectKey,
            String nuevoIssueType) {

        if (nuevoBaseUrl != null) this.baseUrl = limpiarUrl(nuevoBaseUrl);
        if (nuevoEmail != null) this.email = nuevoEmail.trim();
        if (nuevoApiToken != null && !nuevoApiToken.isBlank()) this.apiToken = nuevoApiToken.trim();
        if (nuevoProjectKey != null && !nuevoProjectKey.isBlank()) this.projectKey = nuevoProjectKey.trim().toUpperCase();
        if (nuevoIssueType != null && !nuevoIssueType.isBlank()) this.defaultIssueType = nuevoIssueType.trim();

        Map<String, Object> estado = obtenerEstado();
        if (estaConfigurado()) {
            try {
                Map<String, Object> myself = restClient.get()
                        .uri(this.baseUrl + "/rest/api/3/myself")
                        .header(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                        .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                        .retrieve()
                        .body(new ParameterizedTypeReference<>() {});
                estado.put("pruebaConexionOk", true);
                estado.put("usuarioJira", myself != null ? myself.getOrDefault("displayName", this.email) : this.email);
                estado.put("mensaje", "Conexión verificada correctamente con Jira Cloud.");
            } catch (Exception ex) {
                estado.put("pruebaConexionOk", false);
                estado.put("mensaje", "Configuración guardada, pero Jira rechazó la prueba de conexión: " + ex.getMessage());
            }
        } else {
            estado.put("pruebaConexionOk", false);
            estado.put("mensaje", "Faltan credenciales completas (URL, email, API token y Project Key). Operando en modo simulación.");
        }
        return estado;
    }

    @Transactional
    public Solicitud sincronizarSolicitud(Solicitud solicitud) {
        if (solicitud == null) {
            throw new BusinessException("La solicitud no existe.");
        }

        // Si ya tiene issue real en Jira Cloud, agregamos comentario de actualización de estado
        if (estaConfigurado() && !vacio(solicitud.getJiraIssueKey()) && !solicitud.getJiraIssueKey().contains("-SIM-")) {
            agregarComentarioJira(
                    solicitud.getJiraIssueKey(),
                    "Actualización desde Arte Andino (" + solicitud.getCodigo() + "): Estado="
                            + solicitud.getEstado() + ", Escalamiento=" + solicitud.getNivelEscalamiento()
                            + (solicitud.getAsignadoNombre() != null ? ", Asignado=" + solicitud.getAsignadoNombre() : "")
                            + (solicitud.getRespuestaResolucion() != null ? " | Respuesta: " + solicitud.getRespuestaResolucion() : "")
            );
            intentarTransicionarJira(solicitud);
            solicitud.setJiraEstado("SINCRONIZADO");
            solicitud.setJiraUltimaSincronizacion(LocalDateTime.now());
            return solicitudRepository.save(solicitud);
        }

        if (!estaConfigurado()) {
            String prefijo = vacio(projectKey) ? "ART" : projectKey.toUpperCase();
            if (vacio(solicitud.getJiraIssueKey())) {
                long seq = solicitud.getId() != null ? (1000 + solicitud.getId()) : System.currentTimeMillis() % 9000;
                solicitud.setJiraIssueKey(prefijo + "-SIM-" + seq);
            }
            String base = !vacio(baseUrl) ? limpiarUrl(baseUrl) : "https://arteandino.atlassian.net";
            solicitud.setJiraIssueUrl(base + "/browse/" + solicitud.getJiraIssueKey());
            solicitud.setJiraEstado("SIMULADO");
            solicitud.setJiraUltimaSincronizacion(LocalDateTime.now());
            return solicitudRepository.save(solicitud);
        }

        // Crear issue real en Jira Cloud REST API v3
        try {
            String issueType = resolverTipoIssue(solicitud.getTipo());
            String resumen = "[" + solicitud.getCodigo() + "] " + solicitud.getAsunto();
            String descripcionTexto = construirDescripcion(solicitud);

            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("project", Map.of("key", projectKey));
            fields.put("summary", resumen.length() > 240 ? resumen.substring(0, 240) : resumen);
            fields.put("issuetype", Map.of("name", issueType));
            fields.put("description", construirAdf(descripcionTexto));
            fields.put("labels", List.of(
                    "arte-andino",
                    "itil",
                    solicitud.getTipo().name().toLowerCase(),
                    solicitud.getPrioridad().name().toLowerCase()
            ));

            Map<String, Object> resp = restClient.post()
                    .uri(limpiarUrl(baseUrl) + "/rest/api/3/issue")
                    .header(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("fields", fields))
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            String key = resp != null && resp.get("key") != null ? resp.get("key").toString() : null;
            if (vacio(key)) {
                throw new BusinessException("Jira no devolvió la clave del issue creado.");
            }
            solicitud.setJiraIssueKey(key);
            solicitud.setJiraIssueUrl(limpiarUrl(baseUrl) + "/browse/" + key);
            solicitud.setJiraEstado("SINCRONIZADO");
            solicitud.setJiraUltimaSincronizacion(LocalDateTime.now());
            return solicitudRepository.save(solicitud);
        } catch (Exception ex) {
            log.warn("No se pudo crear issue en Jira Cloud para {}: {}", solicitud.getCodigo(), ex.getMessage());
            solicitud.setJiraEstado("ERROR");
            solicitud.setJiraUltimaSincronizacion(LocalDateTime.now());
            solicitudRepository.save(solicitud);
            throw new BusinessException("Error al sincronizar con Jira Cloud: " + ex.getMessage());
        }
    }

    /** Sincronización silenciosa en segundo plano si Jira real está configurado (no rompe el flujo principal). */
    public void notificarCambioSilencioso(Solicitud solicitud, String eventoDetalle) {
        if (!estaConfigurado() || solicitud == null || vacio(solicitud.getJiraIssueKey())
                || solicitud.getJiraIssueKey().contains("-SIM-")) {
            return;
        }
        try {
            agregarComentarioJira(solicitud.getJiraIssueKey(), eventoDetalle);
            intentarTransicionarJira(solicitud);
            solicitud.setJiraEstado("SINCRONIZADO");
            solicitud.setJiraUltimaSincronizacion(LocalDateTime.now());
            solicitudRepository.save(solicitud);
        } catch (Exception ex) {
            log.warn("No se pudo notificar actualización a Jira ({}): {}", solicitud.getJiraIssueKey(), ex.getMessage());
        }
    }

    private void agregarComentarioJira(String issueKey, String texto) {
        restClient.post()
                .uri(limpiarUrl(baseUrl) + "/rest/api/3/issue/" + issueKey + "/comment")
                .header(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("body", construirAdf(texto)))
                .retrieve()
                .toBodilessEntity();
    }

    @SuppressWarnings("unchecked")
    private void intentarTransicionarJira(Solicitud solicitud) {
        if (solicitud.getEstado() == EstadoSolicitud.ABIERTA) return;
        try {
            Map<String, Object> resp = restClient.get()
                    .uri(limpiarUrl(baseUrl) + "/rest/api/3/issue/" + solicitud.getJiraIssueKey() + "/transitions")
                    .header(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (resp == null || !(resp.get("transitions") instanceof List<?> transitions)) return;

            boolean buscaCerrar = solicitud.getEstado() == EstadoSolicitud.RESUELTA
                    || solicitud.getEstado() == EstadoSolicitud.CERRADA
                    || solicitud.getEstado() == EstadoSolicitud.APROBADA;
            List<String> keywords = buscaCerrar
                    ? List.of("done", "listo", "resuel", "cerrad", "finaliz", "complet")
                    : List.of("progress", "curso", "proceso");

            for (Object item : transitions) {
                if (!(item instanceof Map<?, ?> t)) continue;
                String name = String.valueOf(t.get("name")).toLowerCase();
                if (keywords.stream().anyMatch(name::contains)) {
                    restClient.post()
                            .uri(limpiarUrl(baseUrl) + "/rest/api/3/issue/" + solicitud.getJiraIssueKey() + "/transitions")
                            .header(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(Map.of("transition", Map.of("id", String.valueOf(t.get("id")))))
                            .retrieve()
                            .toBodilessEntity();
                    break;
                }
            }
        } catch (Exception ignored) {
            // Transición opcional según el workflow del proyecto Jira
        }
    }

    private String resolverTipoIssue(TipoSolicitud tipo) {
        if (!vacio(defaultIssueType)) return defaultIssueType;
        return tipo == TipoSolicitud.INCIDENTE ? "Bug" : "Task";
    }

    private String construirDescripcion(Solicitud s) {
        StringBuilder sb = new StringBuilder();
        sb.append("Ticket generado desde Arte Andino (ITIL 4)\n");
        sb.append("Código interno: ").append(s.getCodigo()).append("\n");
        sb.append("Tipo: ").append(s.getTipo()).append(" | Prioridad: ").append(s.getPrioridad()).append("\n");
        sb.append("Impacto: ").append(s.getImpacto()).append(" | Urgencia: ").append(s.getUrgencia()).append("\n");
        sb.append("Nivel de escalamiento: ").append(s.getNivelEscalamiento()).append("\n");
        if (!vacio(s.getServicioAfectado())) {
            sb.append("Servicio afectado: ").append(s.getServicioAfectado()).append("\n");
        }
        if (!vacio(s.getSolicitanteEmail())) {
            sb.append("Solicitante: ").append(s.getSolicitanteNombre() != null ? s.getSolicitanteNombre() + " " : "")
                    .append("<").append(s.getSolicitanteEmail()).append(">\n");
        }
        sb.append("\nDescripción:\n").append(s.getDescripcion());
        return sb.toString();
    }

    private Map<String, Object> construirAdf(String texto) {
        return Map.of(
                "type", "doc",
                "version", 1,
                "content", List.of(
                        Map.of(
                                "type", "paragraph",
                                "content", List.of(Map.of("type", "text", "text", texto))
                        )
                )
        );
    }

    private String basicAuthHeader() {
        String raw = (email == null ? "" : email) + ":" + (apiToken == null ? "" : apiToken);
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private String limpiarUrl(String url) {
        if (url == null) return "";
        return url.trim().replaceAll("/+$", "");
    }

    private boolean vacio(String s) {
        return s == null || s.isBlank();
    }
}
