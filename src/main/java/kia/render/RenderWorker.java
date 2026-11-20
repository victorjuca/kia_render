package kia.render;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Barredora de kia-render: cada INTERVALO_SEG revisa la fila y toma UN proceso de Renderizar (tipo 2).
 * Con UN_PROCESO_POR_MAQUINA solo trabaja si ningun otro servicio de esta maquina tiene un proceso.
 */
@Component
public class RenderWorker {

    private static final Logger log = LoggerFactory.getLogger(RenderWorker.class);

    /** Lo que se ve en GET /api/estado. */
    public record Estado(boolean activo, String detalle, Integer proceso, String ruta, String paso, Instant inicio, Instant ultimaRevision) {
    }

    private final Fila fila;
    private final RenderService render;
    private final RenderProperties cfg;
    private final AtomicBoolean deteniendo = new AtomicBoolean(false);
    /** El proceso en curso se paso de tipo_proceso.duracion: se cancela y se manda a "Proceso sin terminar". */
    private final AtomicBoolean vencido = new AtomicBoolean(false);
    private final ScheduledExecutorService vigilante =
            Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "kia-vigilante"));
    private volatile List<String> faltan = List.of();
    private volatile Fila.Proceso enCurso;
    private volatile String paso = "";
    private volatile Instant inicio, ultimaRevision, ultimoBarrido;

    public RenderWorker(Fila fila, RenderService render, RenderProperties cfg) {
        this.fila = fila;
        this.render = render;
        this.cfg = cfg;
    }

    @PostConstruct
    void arranca() {
        faltan = Recursos.configura(cfg);
        if (faltan.isEmpty()) {
            Fila.Registro reg = fila.registrarMaquina();
            if (reg.nueva()) {
                log.info("Maquina registrada automaticamente en la DB: {}", cfg.getMaquinaId());
            }
            if (reg.vinculada()) {
                log.info("Proceso Renderizar vinculado a la maquina {}", cfg.getMaquinaId());
            }
            log.info("kia-render iniciado. Máquina: {} | Proyectos: {} | Temporales: {} | Drive: {}",
                    cfg.getMaquinaId(), cfg.getPathMain(), cfg.getKiaTemp(), cfg.isDriveHabilitado() ? "sí" : "NO (pruebas)");
        } else {
            log.error("Falta configurar: {} (revisa el archivo .env). No se tomarán procesos.", String.join(", ", faltan));
        }
    }

    @Scheduled(fixedDelayString = "${kia.intervalo-seg:10}", initialDelay = 3, timeUnit = TimeUnit.SECONDS)
    public void vuelta() {
        if (!faltan.isEmpty() || deteniendo.get()) {
            return;
        }
        ultimaRevision = Instant.now();
        try {
            barre();
            unaVuelta();
        } catch (Exception e) {
            log.error("Error revisando la fila (se reintenta)", e);
        }
    }

    /**
     * Una vez por minuto: los procesos que quedaron colgados en otra maquina (o en esta, si murio sin poder
     * marcarlos) se mandan a Proceso sin terminar.
     */
    private void barre() {
        if (ultimoBarrido != null && Duration.between(ultimoBarrido, Instant.now()).toSeconds() < cfg.getBarridoSeg()) {
            return;
        }
        ultimoBarrido = Instant.now();
        int n = fila.barreVencidos();
        if (n > 0) {
            log.warn("Barridos {} proceso(s) que se pasaron de su límite de tiempo", n);
        }
    }

    /** Toma y ejecuta un proceso. true si trabajo en algo. */
    boolean unaVuelta() throws Exception {
        Fila.Retorno proc = fila.esProcesadora();
        if (!proc.ok()) {
            log.debug("Esta máquina no procesa: {}", proc.descripcion());
            return false;
        }
        List<Fila.Proceso> pendientes = fila.pendientes(Fila.TIPO_RENDERIZAR);
        if (pendientes.isEmpty()) {
            return false;
        }
        Optional<Connection> candado = cfg.isUnProcesoPorMaquina() ? fila.tomaCandado() : Optional.empty();
        if (cfg.isUnProcesoPorMaquina() && candado.isEmpty()) {
            log.debug("Otro servicio de esta máquina tiene un proceso; se espera");
            return false;
        }
        try {
            for (Fila.Proceso p : pendientes) {
                Fila.Retorno r = fila.iniciar(p.id());
                if (!fila.asignado(r)) {
                    log.debug("Proceso {} no asignado: {}", p.id(), r.descripcion());
                    continue;
                }
                ejecuta(p);
                return true;   // un proceso a la vez
            }
            return false;
        } finally {
            candado.ifPresent(fila::sueltaCandado);
        }
    }

    private void ejecuta(Fila.Proceso p) {
        enCurso = p;
        inicio = Instant.now();
        paso = "Iniciando";
        vencido.set(false);
        String nombre = etiqueta(p);
        long limiteSeg = limiteSeg(p);
        log.info("== Renderizar #{}: {}{}", p.id(), nombre, limiteSeg > 0 ? " (límite " + limiteSeg / 60 + " min)" : "");
        List<ScheduledFuture<?>> relojes = arranca(p, nombre, limiteSeg);
        try {
            render.renderiza(p, m -> {
                paso = m;
                log.info("   #{} {}", p.id(), m);
            }, () -> deteniendo.get() || vencido.get());
            if (deteniendo.get()) {
                return;   // detener() ya lo marco con error
            }
            if (vencido.get()) {
                marcaVencido(p, nombre, limiteSeg);
                return;
            }
            fila.terminar(p);
            fila.etapaAvance(p.cancionId(), "renderizar");
            log.info("== Terminado #{} {} en {} s", p.id(), nombre, Duration.between(inicio, Instant.now()).toSeconds());
        } catch (Exception e) {
            if (deteniendo.get()) {
                return;
            }
            if (vencido.get()) {
                // la excepcion es consecuencia de haberlo cancelado: el motivo real es el tiempo
                marcaVencido(p, nombre, limiteSeg);
                return;
            }
            log.error("Error en el proceso #{} ({})", p.id(), nombre, e);
            fila.error(p.id(), "Error en Renderizar (kia-render): " + e.getMessage());
        } finally {
            relojes.forEach(f -> f.cancel(false));
            enCurso = null;
            paso = "";
            inicio = null;
        }
    }

    /** Segundos que puede durar este proceso: tipo_proceso.duracion por LIMITE_FACTOR. 0 = sin limite. */
    private long limiteSeg(Fila.Proceso p) {
        if (!cfg.isLimiteActivo()) {
            return 0;
        }
        int minutos = fila.limiteMinutos(p.tipo());
        if (minutos <= 0) {
            // el tipo no tiene duracion configurada en la base: sin un limite el proceso se queda
            // En Proceso para siempre si se cuelga, asi que se usa el default del servicio
            minutos = cfg.getLimiteDefaultMin();
            if (minutos > 0) {
                log.warn("El tipo de proceso {} no tiene duracion en la base; se usa el límite por defecto de {} min",
                        p.tipo(), minutos);
            }
        }
        return minutos > 0 ? (long) (minutos * 60 * cfg.getLimiteFactor()) : 0;
    }

    /**
     * Los dos relojes del proceso. Un render colgado casi siempre esta atorado dentro de ffmpeg, asi que
     * primero se intenta cancelarlo por las buenas (la bandera que renderiza() consulta entre pasos, mas un
     * interrupt que hace que el waitFor de FFmpeg.ejecuta destruya el proceso) y, si pasada la gracia sigue
     * sin soltar, se marca el proceso y se tumba el servicio para que arranque limpio (restart: unless-stopped).
     */
    private List<ScheduledFuture<?>> arranca(Fila.Proceso p, String nombre, long limiteSeg) {
        if (limiteSeg <= 0) {
            return List.of();
        }
        Thread hilo = Thread.currentThread();
        ScheduledFuture<?> aviso = vigilante.schedule(() -> {
            vencido.set(true);
            log.error("== VENCIDO #{} ({}): pasó de {} min; se cancela el render", p.id(), nombre, limiteSeg / 60);
            hilo.interrupt();
        }, limiteSeg, TimeUnit.SECONDS);
        ScheduledFuture<?> remate = vigilante.schedule(() -> {
            log.error("== VENCIDO #{}: no soltó en {} s; se marca el proceso y se reinicia el servicio",
                    p.id(), cfg.getLimiteGraciaSeg());
            try {
                fila.error(p.id(), motivoVencido(limiteSeg));
            } catch (Exception e) {
                log.error("No se pudo marcar el proceso #{} como sin terminar", p.id(), e);
            }
            Runtime.getRuntime().halt(1);   // halt y no exit: @PreDestroy volveria a marcarlo
        }, limiteSeg + Math.max(cfg.getLimiteGraciaSeg(), 5), TimeUnit.SECONDS);
        return List.of(aviso, remate);
    }

    private void marcaVencido(Fila.Proceso p, String nombre, long limiteSeg) {
        log.error("== Sin terminar #{} {} a los {} s: pasó de {} min", p.id(), nombre,
                Duration.between(inicio, Instant.now()).toSeconds(), limiteSeg / 60);
        try {
            fila.error(p.id(), motivoVencido(limiteSeg));
        } catch (Exception e) {
            log.error("No se pudo marcar el proceso #{} como sin terminar", p.id(), e);
        }
    }

    private String motivoVencido(long limiteSeg) {
        return "Excedió el límite de " + limiteSeg / 60 + " min del tipo de proceso "
                + "(se marcó como Proceso sin terminar)";
    }

    /** Ctrl+C / docker stop: si habia un proceso a medias se marca con error para poder reiniciarlo. */
    @PreDestroy
    void detener() {
        deteniendo.set(true);
        vigilante.shutdownNow();
        Fila.Proceso p = enCurso;
        if (p != null) {
            fila.error(p.id(), "kia-render se detuvo a la mitad del proceso; reinícialo.");
            log.warn("Detenido a la mitad del proceso #{} ({})", p.id(), etiqueta(p));
        }
    }

    /** "Artista - Cancion (KEY)" del proceso para los logs; si no se encuentra en la base, la ruta. */
    private String etiqueta(Fila.Proceso p) {
        try {
            Optional<Fila.Cancion> c = p.cancionId() != null && p.cancionId() > 0 ? fila.cancionPorId(p.cancionId()) : Optional.empty();
            if (c.isEmpty() && p.path() != null && !p.path().isBlank()) {
                java.io.File f = Proyecto.resolver(p.path(), cfg.getPathMain(), cfg.getPathMainAlias());
                java.io.File carpeta = f.getParentFile();
                if (carpeta != null && Proyecto.esKey(carpeta.getName())) {
                    c = fila.cancionPorKey(carpeta.getName());
                }
            }
            if (c.isPresent()) {
                return c.get().tema() + " (" + c.get().key() + ")";
            }
        } catch (Exception e) {
            log.debug("No se pudo armar el nombre de la canción del proceso {}", p.id(), e);
        }
        return p.path();
    }

    public Estado estado() {
        Fila.Proceso p = enCurso;
        String detalle = !faltan.isEmpty() ? "Falta configurar: " + String.join(", ", faltan)
                : p != null ? "Renderizando" : "Esperando procesos";
        return new Estado(faltan.isEmpty(), detalle, p == null ? null : p.id(), p == null ? null : p.path(), paso, inicio, ultimaRevision);
    }
}
