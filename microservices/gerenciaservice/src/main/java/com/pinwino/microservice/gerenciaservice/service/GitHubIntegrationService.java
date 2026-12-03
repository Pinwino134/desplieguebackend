package com.pinwino.microservice.gerenciaservice.service;

import com.pinwino.microservice.gerenciaservice.exception.BusinessException;
import com.pinwino.microservice.gerenciaservice.model.Cambio;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * Integración real con GitHub REST API v3 para Gestión de Cambios (Desarrollo -> Producción).
 * - Consulta ramas, Pull Requests, commits recientes y ejecuciones de GitHub Actions en vivo
 *   (funciona incluso sin token en repositorios públicos).
 * - Con GITHUB_TOKEN configurado (por entorno o desde la interfaz de Administración), permite:
 *   1) Crear Pull Requests desde rama de desarrollo (ej. Alheni / dev) hacia producción (main),
 *   2) Promover (hacer merge) de Pull Requests aprobados por Gerencia (CAB) hacia main para disparar CI/CD.
 */
@Service
@Slf4j
public class GitHubIntegrationService {

    private static final String GH_API = "https://api.github.com";
    private final RestClient restClient = RestClient.builder().build();

    @Value("${github.token:}")
    private volatile String token;

    @Value("${github.backend-repo:Pinwino134/desplieguebackend}")
    private volatile String backendRepo;

    @Value("${github.frontend-repo:Alheni/front_web_Artesania}")
    private volatile String frontendRepo;

    public boolean tieneToken() {
        return token != null && !token.isBlank();
    }

    public Map<String, Object> obtenerEstado() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("tokenConfigurado", tieneToken());
        res.put("modo", tieneToken() ? "LECTURA_Y_PROMOCION_REAL" : "LECTURA_PUBLICA");
        res.put("backendRepo", backendRepo);
        res.put("frontendRepo", frontendRepo);
        res.put("repositorios", List.of(
                Map.of("id", "backend", "nombre", backendRepo, "url", "https://github.com/" + backendRepo),
                Map.of("id", "frontend", "nombre", frontendRepo, "url", "https://github.com/" + frontendRepo)
        ));
        return res;
    }

    public Map<String, Object> actualizarConfiguracion(String nuevoToken, String nuevoBackendRepo, String nuevoFrontendRepo) {
        if (nuevoToken != null && !nuevoToken.isBlank()) this.token = nuevoToken.trim();
        if (nuevoBackendRepo != null && !nuevoBackendRepo.isBlank()) this.backendRepo = nuevoBackendRepo.trim();
        if (nuevoFrontendRepo != null && !nuevoFrontendRepo.isBlank()) this.frontendRepo = nuevoFrontendRepo.trim();

        Map<String, Object> estado = obtenerEstado();
        if (tieneToken()) {
            try {
                Map<String, Object> user = getMap("/user");
                estado.put("pruebaConexionOk", true);
                estado.put("usuarioGithub", user != null ? user.get("login") : "autenticado");
                estado.put("mensaje", "Token de GitHub validado correctamente (" + estado.get("usuarioGithub") + ").");
            } catch (Exception ex) {
                estado.put("pruebaConexionOk", false);
                estado.put("mensaje", "Token guardado, pero GitHub rechazó la autenticación: " + ex.getMessage());
            }
        } else {
            estado.put("pruebaConexionOk", true);
            estado.put("mensaje", "Repositorios actualizados (modo lectura pública; agrega un PAT para crear/fusionar PRs desde la web).");
        }
        return estado;
    }

    public String resolverRepo(String repoParam) {
        if (repoParam == null || repoParam.isBlank() || "backend".equalsIgnoreCase(repoParam)) {
            return backendRepo;
        }
        if ("frontend".equalsIgnoreCase(repoParam)) {
            return frontendRepo;
        }
        if (!repoParam.matches("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")) {
            throw new BusinessException("Formato de repositorio inválido (usa owner/repo)");
        }
        return repoParam;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> obtenerResumenRepositorio(String repoParam) {
        String repo = resolverRepo(repoParam);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("repositorio", repo);
        res.put("url", "https://github.com/" + repo);
        res.put("tokenConfigurado", tieneToken());

        // Ramas
        List<Map<String, Object>> ramas = new ArrayList<>();
        try {
            List<Map<String, Object>> raw = getList("/repos/" + repo + "/branches?per_page=20");
            for (Map<String, Object> b : raw) {
                Map<String, Object> commit = b.get("commit") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                ramas.add(Map.of(
                        "nombre", String.valueOf(b.getOrDefault("name", "")),
                        "sha", abreviarSha(String.valueOf(commit.getOrDefault("sha", ""))),
                        "protegida", Boolean.TRUE.equals(b.get("protected"))
                ));
            }
        } catch (Exception ex) {
            res.put("errorRamas", ex.getMessage());
        }
        res.put("ramas", ramas);

        // Pull Requests (Desarrollo -> Producción)
        List<Map<String, Object>> prs = new ArrayList<>();
        try {
            List<Map<String, Object>> raw = getList("/repos/" + repo + "/pulls?state=all&per_page=12");
            for (Map<String, Object> pr : raw) {
                Map<String, Object> head = pr.get("head") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                Map<String, Object> base = pr.get("base") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                Map<String, Object> user = pr.get("user") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                boolean merged = pr.get("merged_at") != null;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("numero", pr.get("number"));
                item.put("titulo", pr.get("title"));
                item.put("estado", merged ? "MERGED" : String.valueOf(pr.getOrDefault("state", "open")).toUpperCase());
                item.put("ramaOrigen", head.get("ref"));
                item.put("ramaDestino", base.get("ref"));
                item.put("autor", user.get("login"));
                item.put("url", pr.get("html_url"));
                item.put("creadoEn", pr.get("created_at"));
                item.put("fusionadoEn", pr.get("merged_at"));
                prs.add(item);
            }
        } catch (Exception ex) {
            res.put("errorPullRequests", ex.getMessage());
        }
        res.put("pullRequests", prs);

        // Commits recientes
        List<Map<String, Object>> commits = new ArrayList<>();
        try {
            List<Map<String, Object>> raw = getList("/repos/" + repo + "/commits?per_page=8");
            for (Map<String, Object> c : raw) {
                Map<String, Object> inner = c.get("commit") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                Map<String, Object> author = inner.get("author") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                String msg = String.valueOf(inner.getOrDefault("message", ""));
                String primeraLinea = msg.contains("\n") ? msg.substring(0, msg.indexOf('\n')) : msg;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sha", abreviarSha(String.valueOf(c.getOrDefault("sha", ""))));
                item.put("mensaje", primeraLinea);
                item.put("autor", author.get("name"));
                item.put("fecha", author.get("date"));
                item.put("url", c.get("html_url"));
                commits.add(item);
            }
        } catch (Exception ex) {
            res.put("errorCommits", ex.getMessage());
        }
        res.put("commits", commits);

        // GitHub Actions CI/CD runs
        List<Map<String, Object>> runs = new ArrayList<>();
        try {
            Map<String, Object> wfResp = getMap("/repos/" + repo + "/actions/runs?per_page=6");
            if (wfResp != null && wfResp.get("workflow_runs") instanceof List<?> rawRuns) {
                for (Object obj : rawRuns) {
                    if (!(obj instanceof Map<?, ?> r)) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", r.get("id"));
                    item.put("nombre", r.get("name"));
                    item.put("rama", r.get("head_branch"));
                    item.put("estado", r.get("status"));
                    item.put("conclusion", r.get("conclusion"));
                    item.put("sha", abreviarSha(r.get("head_sha") != null ? r.get("head_sha").toString() : ""));
                    item.put("url", r.get("html_url"));
                    item.put("fecha", r.get("created_at"));
                    runs.add(item);
                }
            }
        } catch (Exception ex) {
            res.put("errorWorkflows", ex.getMessage());
        }
        res.put("workflows", runs);

        return res;
    }

    public Map<String, Object> crearPullRequest(Cambio cambio, String repoParam, String ramaOrigen, String ramaDestino) {
        if (!tieneToken()) {
            throw new BusinessException("Configura un GitHub Personal Access Token (GITHUB_TOKEN) para crear Pull Requests desde la plataforma.");
        }
        String repo = resolverRepo(repoParam != null && !repoParam.isBlank() ? repoParam : cambio.getRepositorioGithub());
        String head = (ramaOrigen != null && !ramaOrigen.isBlank()) ? ramaOrigen.trim() : cambio.getRamaOrigen();
        String base = (ramaDestino != null && !ramaDestino.isBlank())
                ? ramaDestino.trim()
                : (cambio.getRamaDestino() != null && !cambio.getRamaDestino().isBlank() ? cambio.getRamaDestino() : "main");

        if (head == null || head.isBlank()) {
            throw new BusinessException("Especifica la rama de desarrollo de origen (ej. Alheni).");
        }
        if (head.equals(base)) {
            throw new BusinessException("La rama de origen y destino no pueden ser iguales.");
        }

        String prBody = "### Solicitud de Cambio ITIL: " + cambio.getCodigo() + "\n"
                + "**Tipo:** " + cambio.getTipo() + " | **Riesgo:** " + cambio.getRiesgo() + " | **Impacto:** " + cambio.getImpacto() + "\n\n"
                + "#### Motivo\n" + cambio.getMotivo() + "\n\n"
                + "#### Plan de Implementación\n" + cambio.getPlanImplementacion() + "\n\n"
                + "#### Plan de Reversa (Rollback)\n" + cambio.getPlanReversa();

        try {
            Map<String, Object> resp = restClient.post()
                    .uri(GH_API + "/repos/" + repo + "/pulls")
                    .headers(this::aplicarHeaders)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "title", "[" + cambio.getCodigo() + "] " + cambio.getTitulo(),
                            "head", head,
                            "base", base,
                            "body", prBody
                    ))
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            Integer prNum = resp != null && resp.get("number") instanceof Number n ? n.intValue() : null;
            String prUrl = resp != null && resp.get("html_url") != null ? resp.get("html_url").toString() : null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("repositorio", repo);
            out.put("ramaOrigen", head);
            out.put("ramaDestino", base);
            out.put("prNumero", prNum);
            out.put("prUrl", prUrl);
            return out;
        } catch (Exception ex) {
            throw new BusinessException("No se pudo crear el Pull Request en GitHub (" + repo + " " + head + " -> " + base + "): " + ex.getMessage());
        }
    }

    public Map<String, Object> promoverPullRequest(Cambio cambio, String metodoMerge) {
        if (!tieneToken()) {
            throw new BusinessException("Configura un GitHub Token con permiso 'repo' para fusionar (promover a producción) desde la web.");
        }
        if (cambio.getRepositorioGithub() == null || cambio.getGithubPrNumero() == null) {
            throw new BusinessException("Este cambio no tiene un Pull Request de GitHub vinculado todavía.");
        }
        String repo = resolverRepo(cambio.getRepositorioGithub());
        String metodo = (metodoMerge != null && List.of("merge", "squash", "rebase").contains(metodoMerge.toLowerCase()))
                ? metodoMerge.toLowerCase()
                : "merge";

        try {
            Map<String, Object> resp = restClient.put()
                    .uri(GH_API + "/repos/" + repo + "/pulls/" + cambio.getGithubPrNumero() + "/merge")
                    .headers(this::aplicarHeaders)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "commit_title", "[" + cambio.getCodigo() + "] Promoción a Producción: " + cambio.getTitulo(),
                            "commit_message", "Cambio aprobado por Comité de Cambios (CAB - Gerencia) en Arte Andino.",
                            "merge_method", metodo
                    ))
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});

            String sha = resp != null && resp.get("sha") != null ? abreviarSha(resp.get("sha").toString()) : "merged";
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sha", sha);
            out.put("workflowUrl", "https://github.com/" + repo + "/actions");
            out.put("mensaje", resp != null ? resp.get("message") : "PR fusionado a producción");
            return out;
        } catch (Exception ex) {
            throw new BusinessException("GitHub rechazó la promoción (merge) del PR #" + cambio.getGithubPrNumero() + ": " + ex.getMessage());
        }
    }

    private Map<String, Object> getMap(String path) {
        return restClient.get()
                .uri(GH_API + path)
                .headers(this::aplicarHeaders)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    private List<Map<String, Object>> getList(String path) {
        List<Map<String, Object>> body = restClient.get()
                .uri(GH_API + path)
                .headers(this::aplicarHeaders)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
        return body == null ? List.of() : body;
    }

    private void aplicarHeaders(HttpHeaders h) {
        h.set(HttpHeaders.ACCEPT, "application/vnd.github+json");
        h.set("X-GitHub-Api-Version", "2022-11-28");
        h.set(HttpHeaders.USER_AGENT, "ArteAndino-ChangeManagement");
        if (tieneToken()) {
            h.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
    }

    private String abreviarSha(String sha) {
        if (sha == null) return "";
        return sha.length() > 8 ? sha.substring(0, 8) : sha;
    }
}
