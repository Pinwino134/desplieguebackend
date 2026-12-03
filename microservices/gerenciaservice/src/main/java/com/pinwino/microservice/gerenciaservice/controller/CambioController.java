package com.pinwino.microservice.gerenciaservice.controller;

import com.pinwino.microservice.gerenciaservice.dto.CambioRequest;
import com.pinwino.microservice.gerenciaservice.model.Cambio;
import com.pinwino.microservice.gerenciaservice.model.CambioHistorial;
import com.pinwino.microservice.gerenciaservice.service.CambioService;
import com.pinwino.microservice.gerenciaservice.service.GitHubIntegrationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Gestión de cambios. El gateway deja pasar solo a ADMINISTRADOR y GERENCIA;
 * la identidad viene de X-Usuario-Id / X-Usuario-Tipo (puestas por el gateway) y
 * el servicio valida qué puede hacer cada rol.
 */
@RestController
@RequestMapping("/api/v1/cambios")
@RequiredArgsConstructor
public class CambioController {

    private final CambioService cambioService;
    private final GitHubIntegrationService gitHubIntegrationService;

    @GetMapping("/resumen")
    public ResponseEntity<Map<String, Object>> resumen() {
        return ResponseEntity.ok(cambioService.resumen());
    }

    @GetMapping
    public ResponseEntity<List<Cambio>> listar(
            @RequestParam(required = false) String estado,
            @RequestParam(required = false) String tipo,
            @RequestParam(required = false) String riesgo) {
        return ResponseEntity.ok(cambioService.listar(estado, tipo, riesgo));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Cambio> obtener(@PathVariable Long id) {
        return ResponseEntity.ok(cambioService.obtener(id));
    }

    @GetMapping("/{id}/historial")
    public ResponseEntity<List<CambioHistorial>> historial(@PathVariable Long id) {
        return ResponseEntity.ok(cambioService.historial(id));
    }

    @PostMapping
    public ResponseEntity<Cambio> crear(
            @RequestBody CambioRequest req,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(cambioService.crear(usuarioId, tipoActor, req));
    }

    @PostMapping("/{id}/comentarios")
    public ResponseEntity<Cambio> comentar(
            @PathVariable Long id,
            @RequestBody Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.comentar(id, usuarioId, tipoActor, texto(cuerpo, "texto")));
    }

    @PostMapping("/{id}/evaluar")
    public ResponseEntity<Cambio> evaluar(
            @PathVariable Long id,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.evaluar(id, usuarioId, tipoActor));
    }

    @PostMapping("/{id}/decision")
    public ResponseEntity<Cambio> decidir(
            @PathVariable Long id,
            @RequestBody Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        boolean aprobado = Boolean.parseBoolean(String.valueOf(cuerpo.get("aprobado")));
        return ResponseEntity.ok(
                cambioService.decidir(id, usuarioId, tipoActor, aprobado, texto(cuerpo, "motivo")));
    }

    @PostMapping("/{id}/implementar")
    public ResponseEntity<Cambio> implementar(
            @PathVariable Long id,
            @RequestBody Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.implementar(
                id, usuarioId, tipoActor, texto(cuerpo, "resultado"), texto(cuerpo, "notas")));
    }

    @PostMapping("/{id}/verificar")
    public ResponseEntity<Cambio> verificar(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.verificar(
                id, usuarioId, tipoActor, cuerpo == null ? null : texto(cuerpo, "notas")));
    }

    @PostMapping("/{id}/cerrar")
    public ResponseEntity<Cambio> cerrar(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.cerrar(
                id, usuarioId, tipoActor, cuerpo == null ? null : texto(cuerpo, "notas")));
    }

    @PostMapping("/{id}/cancelar")
    public ResponseEntity<Cambio> cancelar(
            @PathVariable Long id,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        return ResponseEntity.ok(cambioService.cancelar(id, usuarioId, tipoActor));
    }

    // =========================================================
    // INTEGRACIÓN GITHUB (DESARROLLO -> PRODUCCIÓN / CI-CD)
    // =========================================================

    @GetMapping("/github/estado")
    public ResponseEntity<Map<String, Object>> estadoGithub() {
        return ResponseEntity.ok(gitHubIntegrationService.obtenerEstado());
    }

    @PostMapping("/github/config")
    public ResponseEntity<?> configurarGithub(
            @RequestBody Map<String, Object> cuerpo,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        if (!CambioService.ADMIN.equalsIgnoreCase(tipoActor)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("status", 403, "mensaje", "Solo ADMINISTRADOR puede configurar el token de GitHub"));
        }
        return ResponseEntity.ok(gitHubIntegrationService.actualizarConfiguracion(
                texto(cuerpo, "token"),
                texto(cuerpo, "backendRepo"),
                texto(cuerpo, "frontendRepo")
        ));
    }

    @GetMapping("/github/resumen")
    public ResponseEntity<Map<String, Object>> resumenGithub(
            @RequestParam(required = false) String repo) {
        return ResponseEntity.ok(gitHubIntegrationService.obtenerResumenRepositorio(repo));
    }

    @PostMapping("/{id}/github/crear-pr")
    public ResponseEntity<Cambio> crearPrGithub(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        Cambio cambio = cambioService.obtener(id);
        String repo = cuerpo != null ? texto(cuerpo, "repositorio") : null;
        String origen = cuerpo != null ? texto(cuerpo, "ramaOrigen") : null;
        String destino = cuerpo != null ? texto(cuerpo, "ramaDestino") : null;
        Map<String, Object> pr = gitHubIntegrationService.crearPullRequest(cambio, repo, origen, destino);
        Cambio actualizado = cambioService.registrarVinculoGithub(
                id,
                usuarioId,
                tipoActor,
                String.valueOf(pr.get("repositorio")),
                String.valueOf(pr.get("ramaOrigen")),
                String.valueOf(pr.get("ramaDestino")),
                pr.get("prNumero") instanceof Integer n ? n : null,
                pr.get("prUrl") != null ? pr.get("prUrl").toString() : null,
                "PR_ABIERTO",
                "Pull Request #" + pr.get("prNumero") + " creado en GitHub (" + pr.get("ramaOrigen") + " -> " + pr.get("ramaDestino") + ")"
        );
        return ResponseEntity.ok(actualizado);
    }

    @PostMapping("/{id}/github/promover")
    public ResponseEntity<Cambio> promoverGithub(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> cuerpo,
            @RequestHeader("X-Usuario-Id") Long usuarioId,
            @RequestHeader(value = "X-Usuario-Tipo", required = false) String tipoActor) {
        Cambio cambio = cambioService.obtener(id);
        if (cambio.getEstado() != com.pinwino.microservice.gerenciaservice.model.EstadoCambio.APROBADO) {
            throw new com.pinwino.microservice.gerenciaservice.exception.BusinessException(
                    "El cambio debe estar APROBADO por Gerencia (CAB) antes de promoverse a producción.");
        }
        String metodo = cuerpo != null ? texto(cuerpo, "metodoMerge") : "merge";
        String notas = cuerpo != null ? texto(cuerpo, "notas") : null;
        Map<String, Object> mergeRes = gitHubIntegrationService.promoverPullRequest(cambio, metodo);
        Cambio promovido = cambioService.registrarPromocionGithub(
                id,
                usuarioId,
                tipoActor,
                String.valueOf(mergeRes.getOrDefault("sha", "merged")),
                mergeRes.get("workflowUrl") != null ? mergeRes.get("workflowUrl").toString() : null,
                notas
        );
        return ResponseEntity.ok(promovido);
    }

    private String texto(Map<String, Object> cuerpo, String clave) {
        Object valor = cuerpo.get(clave);
        return valor == null ? null : valor.toString();
    }
}
