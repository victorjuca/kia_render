package kia.render;

import java.sql.Array;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Fila de procesos (bitacora_proceso) con las mismas funciones de la base que usa la barredora de kia:
 * sps_procesadora, valida_entrega_procesos, iniciar_proceso_v2, spu_termino_proceso y spu_error_proceso.
 */
@Component
public class Fila {

    public static final int TIPO_RENDERIZAR = 2;
    public static final int URL_LIMPIA = 10, URL_SEGUNDA_VOZ = 9;

    private static final Logger log = LoggerFactory.getLogger(Fila.class);

    public record Proceso(int id, String path, int tipo, Integer cancionId) {
    }

    public record Cancion(int id, String key, String artista, String nombre) {

        /** Nombre con el que se guardan y se suben los videos (igual que kia). */
        public String tema() {
            return artista + " - " + nombre;
        }
    }

    /** Respuesta text[] de las funciones de la base: [estado, descripcion, obj, ...]. */
    public record Retorno(String[] datos) {

        public boolean ok() {
            return datos.length > 0 && "0".equals(datos[0]);
        }

        public String descripcion() {
            return datos.length > 1 ? datos[1] : "sin respuesta";
        }

        public String get(int i) {
            return datos.length > i ? datos[i] : null;
        }
    }

    private final DataSource ds;
    private final RenderProperties cfg;

    public Fila(DataSource ds, RenderProperties cfg) {
        this.ds = ds;
        this.cfg = cfg;
    }

    // ------------------------------------------------------------------ fila

    /** Resultado del registro al arrancar: si la maquina se dio de alta ahora y si se le vinculo Renderizar. */
    public record Registro(boolean nueva, boolean vinculada) {
    }

    /**
     * Al arrancar: si esta maquina (maquinaId) no existe en la tabla maquina la da de alta, y en cualquier caso le
     * vincula en maquina_proceso el tipo Renderizar (2) si le falta. Si ya estaba vinculado no se toca (si en la
     * pantalla Maquinas se desactivo, se respeta).
     */
    public Registro registrarMaquina() {
        try (Connection cn = ds.getConnection()) {
            int maquinaIdDb = -1;
            try (PreparedStatement ps = cn.prepareStatement("SELECT id FROM maquina WHERE mac = ?")) {
                ps.setString(1, cfg.getMaquinaId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        maquinaIdDb = rs.getInt(1);
                    }
                }
            }
            boolean nueva = maquinaIdDb <= 0;
            if (nueva) {
                String nombrePc;
                try {
                    nombrePc = InetAddress.getLocalHost().getHostName();
                } catch (Exception e) {
                    nombrePc = "kia-render";
                }
                String sobrenombre = nombrePc + " (" + System.getProperty("os.name", "") + ")";
                try (PreparedStatement ps = cn.prepareStatement(
                        "INSERT INTO maquina (mac, nombre_pc, nombre_usuario, is_procesador, sobrenombre, usuario_id) "
                        + "VALUES (?, ?, ?, true, ?, 1) RETURNING id")) {
                    ps.setString(1, cfg.getMaquinaId());
                    ps.setString(2, nombrePc);
                    ps.setString(3, System.getProperty("user.name", "render"));
                    ps.setString(4, sobrenombre);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            maquinaIdDb = rs.getInt(1);
                        }
                    }
                }
            }
            boolean vinculada = false;
            if (maquinaIdDb > 0) {
                // maquina_proceso no tiene llave unica (maquina_id, tipo_proceso_id): se revisa antes para no duplicar
                try (PreparedStatement ps = cn.prepareStatement(
                        "INSERT INTO maquina_proceso (maquina_id, tipo_proceso_id, procesa, numero_ejecuta) SELECT ?, ?, true, 1 "
                        + "WHERE NOT EXISTS (SELECT 1 FROM maquina_proceso WHERE maquina_id = ? AND tipo_proceso_id = ?)")) {
                    ps.setInt(1, maquinaIdDb);
                    ps.setInt(2, TIPO_RENDERIZAR);
                    ps.setInt(3, maquinaIdDb);
                    ps.setInt(4, TIPO_RENDERIZAR);
                    vinculada = ps.executeUpdate() > 0;
                }
            }
            return new Registro(nueva, vinculada);
        } catch (Exception e) {
            log.warn("No se pudo verificar/registrar la maquina en la DB: {}", e.getMessage());
            return new Registro(false, false);
        }
    }

    public Retorno esProcesadora() throws SQLException {
        return arreglo("select * from sps_procesadora(?)", cfg.getMaquinaId());
    }

    public List<Proceso> pendientes(int tipo) throws SQLException {
        List<Proceso> l = new ArrayList<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "select id, path, id_tipo_proceso, cancion_id from valida_entrega_procesos(?)")) {
            ps.setString(1, cfg.getMaquinaId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getInt(3) == tipo) {
                        int cid = rs.getInt(4);
                        l.add(new Proceso(rs.getInt(1), rs.getString(2), tipo, rs.wasNull() ? null : cid));
                    }
                }
            }
        }
        return l;
    }

    /** Asigna el proceso a esta maquina (En Proceso) respetando los limites de maquina_proceso. */
    public Retorno iniciar(int idProceso) throws SQLException {
        return arreglo("select * from iniciar_proceso_v2(?, ?)", cfg.getMaquinaId(), idProceso);
    }

    public boolean asignado(Retorno r) {
        return r.ok() && "true".equalsIgnoreCase(r.get(3));
    }

    /**
     * Marca una etapa del avance de la cancion (ver sql/avance_canciones.sql de kia_web_php_2).
     *
     * El porcentaje no se calcula aqui: la base lo recalcula sola al registrarse la etapa.
     * Si falla solo se avisa, porque el render ya termino bien y el avance se puede
     * recalcular despues; tumbar el proceso por esto seria peor.
     */
    public void etapaAvance(Integer cancionId, String etapa) {
        if (cancionId == null || cancionId <= 0) {
            return;
        }
        try {
            arreglo("select spi_accion_cancion(?, ?::text, ?, ?::text)", cancionId, etapa, 0, "kia-render");
        } catch (Exception e) {
            log.warn("No se pudo registrar la etapa {} de la cancion {}: {}", etapa, cancionId, e.getMessage());
        }
    }

    public void terminar(Proceso p) throws SQLException {
        // Se termina ESE proceso por su id. spu_termino_proceso busca por path + tipo (LIMIT 1, sin orden): si la
        // cancion ya tenia otro render con la misma ruta, terminaba el viejo y el nuevo se quedaba En Proceso.
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement up = c.prepareStatement(
                    "update bitacora_proceso set estado_proceso_id = 3, fecha_hora_estado = now() where id = ?");
                    PreparedStatement hist = c.prepareStatement(
                            "insert into estado_proceso_bitacora (bitacora_proceso_id, estado_proceso_id, fecha_hora) "
                            + "values (?, 3, date_trunc('second', now()))")) {
                up.setInt(1, p.id());
                if (up.executeUpdate() == 0) {
                    throw new SQLException("No existe el proceso " + p.id() + " en la bitácora");
                }
                hist.setInt(1, p.id());
                hist.executeUpdate();
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /**
     * Manda a "Proceso sin terminar" los procesos que se quedaron En Proceso mas alla de su limite. Cubre lo
     * que el vigilante no alcanza: la maquina se apago, el contenedor murio con kill -9 o se perdio la
     * conexion justo antes de marcar el proceso. Regresa cuantos barrio. Si la funcion todavia no existe en
     * la base no pasa nada: se registra en debug y se sigue.
     */
    public int barreVencidos() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("select sps_barre_procesos_vencidos()")) {
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            // si la funcion no existe en la base nadie manda a "Proceso sin terminar" los procesos de
            // maquinas que murieron: hay que verlo en el log, no esconderlo en debug
            log.warn("No se pudo barrer los procesos vencidos ({}): los procesos colgados de otras máquinas "
                    + "se quedarán En Proceso hasta que exista sps_barre_procesos_vencidos en la base", e.getMessage());
            return 0;
        }
    }

    /**
     * tipo_proceso.duracion: minutos que puede durar ese tipo de proceso (0 = sin limite). Se consulta cada
     * vez (es una lectura minima) para que al cambiar el valor en la base no haya que reiniciar el servicio.
     */
    public int limiteMinutos(int tipo) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("select duracion from tipo_proceso where id = ?")) {
            ps.setInt(1, tipo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            log.warn("No se pudo leer el límite del tipo de proceso {}: se ejecuta sin límite", tipo, e);
            return 0;
        }
    }

    /** Ruta guardada en la bitacora para ese proceso (null si no tiene). */
    public String pathDe(int idProceso) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("select path from bitacora_proceso where id = ?")) {
            ps.setInt(1, idProceso);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Guarda la ruta que kia-render calculo para un proceso que se encolo sin ella (lo hace el web). */
    public void fijaPath(int idProceso, String path) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "update bitacora_proceso set path = ? where id = ? and coalesce(trim(path), '') = ''")) {
            ps.setString(1, path);
            ps.setInt(2, idProceso);
            if (ps.executeUpdate() > 0) {
                log.info("Proceso #{}: se guardo la ruta calculada {}", idProceso, path);
            }
        } catch (SQLException e) {
            log.warn("No se pudo guardar la ruta calculada del proceso {}: {}", idProceso, e.getMessage());
        }
    }

    public void error(int idProceso, String mensaje) {
        // bitacora_error.error es varchar(255)
        String m = mensaje == null ? "Error" : mensaje;
        if (m.length() > 255) {
            m = m.substring(0, 120) + "..." + m.substring(m.length() - 130);
        }
        // si esto falla el proceso se queda En Proceso para siempre, asi que se reintenta antes de rendirse
        for (int intento = 1; intento <= 3; intento++) {
            try {
                arreglo("select * from spu_error_proceso(?, ?)", idProceso, m);
                return;
            } catch (SQLException e) {
                log.error("Intento {}/3: no se pudo marcar como sin terminar el proceso {}", intento, idProceso, e);
                if (intento < 3) {
                    try {
                        Thread.sleep(2000L * intento);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
        log.error("El proceso {} se queda En Proceso: lo tiene que barrer sps_barre_procesos_vencidos", idProceso);
    }

    // ------------------------------------------------------------------ cancion

    public Optional<Cancion> cancionPorKey(String key) throws SQLException {
        return cancion("upper(trim(c.key)) = ?", key.toUpperCase());
    }

    public Optional<Cancion> cancionPorId(int id) throws SQLException {
        return cancion("c.id = ?", id);
    }

    private Optional<Cancion> cancion(String where, Object valor) throws SQLException {
        String sql = "SELECT c.id, upper(trim(c.key)) AS key, a.nombre AS artista, c.nombre "
                + "FROM cancion c JOIN artista a ON a.id = c.artista_id WHERE " + where;
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, valor);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(new Cancion(rs.getInt(1), rs.getString(2), rs.getString(3).trim(), rs.getString(4).trim()));
                }
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ archivos de proyectos en Drive (version_2.2.sql de kia)

    public record ArchivoProyecto(String driveId, String md5, int version, boolean borrado) {
    }

    public String parametro(String nombre) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("select valor from parametro where nombre = ?")) {
            ps.setString(1, nombre);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Ultima version de KEY/nombre en el indice proyecto_archivo; null si no esta. */
    public ArchivoProyecto archivoProyecto(String key, String nombre) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "select drive_id, md5, version, borrado from sps_proyecto_archivos(?) where nombre = ?")) {
            ps.setString(1, key.trim().toUpperCase());
            ps.setString(2, nombre);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new ArchivoProyecto(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4)) : null;
            }
        }
    }

    // ------------------------------------------------------------------ urls (Drive)

    /** Id de Drive registrado para la cancion y el tipo de url (10 Limpia, 9 Segunda Voz). */
    public String url(int cancionId, int tipoUrl) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("select * from sps_url_cancion(?, ?)")) {
            ps.setInt(1, cancionId);
            ps.setInt(2, tipoUrl);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("url") : null;
            }
        }
    }

    /** Carpeta de Drive (tipo_url.id_drive) donde se sube ese tipo de url. */
    public String carpetaDrive(int tipoUrl) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("select * from sps_tipo_url()");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (rs.getInt("id") == tipoUrl) {
                    return rs.getString("id_drive");
                }
            }
        }
        return null;
    }

    public Retorno guardaUrl(int cancionId, String url, int tipoUrl) throws SQLException {
        return arreglo("select * from spi_cancion_url(?, ?::text, ?)", cancionId, url, tipoUrl);
    }

    // ------------------------------------------------------------------ un proceso a la vez por maquina

    /**
     * Candado de la base por maquina (pg_try_advisory_lock): mientras este servicio tenga un proceso,
     * los otros servicios de la misma maquina que usen el candado (kia-worker-ia) esperan, y al reves.
     * Se libera al cerrar la conexion que regresa.
     */
    public Optional<Connection> tomaCandado() throws SQLException {
        Connection c = ds.getConnection();
        try (PreparedStatement ps = c.prepareStatement("select pg_try_advisory_lock(hashtext(?))")) {
            ps.setString(1, "kia-proceso:" + cfg.getMaquinaId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getBoolean(1)) {
                    return Optional.of(c);
                }
            }
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        c.close();
        return Optional.empty();
    }

    public void sueltaCandado(Connection c) {
        try (c; PreparedStatement ps = c.prepareStatement("select pg_advisory_unlock(hashtext(?))")) {
            ps.setString(1, "kia-proceso:" + cfg.getMaquinaId());
            ps.execute();
        } catch (SQLException e) {
            log.warn("No se pudo soltar el candado de la maquina (se suelta al cerrar la conexion)", e);
        }
    }

    // ------------------------------------------------------------------

    private Retorno arreglo(String sql, Object... params) throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                if (params[i] == null) {
                    ps.setNull(i + 1, Types.VARCHAR);
                } else {
                    ps.setObject(i + 1, params[i]);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new Retorno(new String[0]);
                }
                Object o = rs.getObject(1);
                if (o instanceof Array a) {
                    Object[] v = (Object[]) a.getArray();
                    String[] s = new String[v.length];
                    for (int i = 0; i < v.length; i++) {
                        s[i] = v[i] == null ? null : v[i].toString();
                    }
                    return new Retorno(s);
                }
                return new Retorno(new String[]{o == null ? null : o.toString()});
            }
        }
    }
}
