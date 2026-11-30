package app.telelink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Descarga por adelantado los trozos de un vídeo HLS y los guarda en memoria hasta que la tele
 * los pide. La tele no espera a que empiece cada descarga, y mientras la web vaya más rápida que
 * el vídeo el móvil acumula un colchón que aguanta los bajones de velocidad.
 */
final class Prefetch {

    /** Un trozo bajado. data es null si el trozo pasa de PIECE_MAX y hay que pedirlo sin guardar. */
    static final class Piece {
        final byte[] data;
        final String type;
        final String path;

        Piece(byte[] data, String type, String path) {
            this.data = data;
            this.type = type;
            this.path = path;
        }
    }

    /** Descargas simultáneas a la web. */
    private static final int PARALLEL = 3;

    /** Memoria máxima del colchón, contada con el trozo más grande visto. */
    private static final long BUDGET = 48L * 1024 * 1024;

    /** Un trozo mayor no se guarda en memoria (listas por rangos de bytes, trozos enormes). */
    static final int PIECE_MAX = 12 * 1024 * 1024;

    private static final int MAX_AHEAD = 6;
    private static final int TRIES = 3;

    /**
     * Tope de seguridad por trozo. Los parones los detecta antes la conexión, que corta tras 25 s
     * sin recibir datos.
     */
    private static final long WAIT_MS = 10 * 60 * 1000L;

    private final Bridge.Item item;
    private final List<String> urls;
    private final ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "telelink-prefetch");
        t.setDaemon(true);
        return t;
    });
    private final Map<Integer, Future<Piece>> pending = new HashMap<>();
    private long maxSeen;
    private volatile boolean closed;

    Prefetch(Bridge.Item item, List<String> urls) {
        this.item = item;
        this.urls = urls;
    }

    List<String> urls() {
        return urls;
    }

    /**
     * Devuelve el trozo i, esperando a que termine de bajar, y encarga los siguientes.
     * Devuelve null si el grupo se ha cerrado (vídeo nuevo o fin del envío).
     */
    Piece take(int i) throws IOException {
        Future<Piece> f;
        synchronized (this) {
            if (closed) return null;
            window(i);
            f = pending.remove(i);
            window(i + 1);
        }
        if (f == null) throw new IOException("trozo " + i + " fuera de la lista");
        try {
            return f.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new IOException("La web tarda demasiado en entregar un trozo del vídeo");
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            throw c instanceof IOException ? (IOException) c : new IOException(String.valueOf(c));
        } catch (InterruptedException | CancellationException e) {
            return null;
        }
    }

    synchronized void close() {
        closed = true;
        for (Future<Piece> f : pending.values()) f.cancel(true);
        pending.clear();
        pool.shutdownNow();
    }

    /** Cuántos trozos caben por delante sin pasar de BUDGET. */
    private int ahead() {
        if (maxSeen == 0) return PARALLEL;
        return (int) Math.max(1, Math.min(MAX_AHEAD, BUDGET / maxSeen));
    }

    /**
     * Deja encargados los trozos [from, from + ahead) y suelta los que quedan fuera, que sobran
     * tras un salto de la tele.
     */
    private void window(int from) {
        if (closed) return;
        int end = Math.min(urls.size(), from + ahead());
        Iterator<Map.Entry<Integer, Future<Piece>>> e = pending.entrySet().iterator();
        while (e.hasNext()) {
            Map.Entry<Integer, Future<Piece>> x = e.next();
            if (x.getKey() < from || x.getKey() >= end) {
                x.getValue().cancel(true);
                e.remove();
            }
        }
        for (int k = Math.max(0, from); k < end; k++) {
            if (pending.containsKey(k)) continue;
            final String url = urls.get(k);
            try {
                pending.put(k, pool.submit(() -> fetch(url)));
            } catch (RejectedExecutionException closedMeanwhile) {
                return;
            }
        }
    }

    private Piece fetch(String url) throws IOException {
        // Un corte de red se reintenta; un error HTTP de la web, no.
        IOException last = null;
        int code = 0;
        for (int t = 0; t < TRIES && code < 400; t++) {
            if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            HttpURLConnection c = Bridge.open(item, url, null);
            try {
                code = c.getResponseCode();
                if (code < 400) {
                    String path = c.getURL().getPath() == null ? "" : c.getURL().getPath();
                    byte[] data = readCapped(c.getInputStream(), c.getContentLengthLong());
                    if (data != null) seen(data.length);
                    return new Piece(data, c.getContentType(), path);
                }
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            } finally {
                c.disconnect();
            }
        }
        if (code >= 400) throw new IOException("La web respondió HTTP " + code + " en un trozo del vídeo");
        throw last != null ? last : new IOException("descarga cancelada");
    }

    private synchronized void seen(long bytes) {
        if (bytes > maxSeen) maxSeen = bytes;
    }

    /** Lee el trozo entero, o devuelve null si pasa de PIECE_MAX. Para si se cancela. */
    private byte[] readCapped(InputStream in, long length) throws IOException {
        if (length > PIECE_MAX) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(length > 0 ? (int) length : 1 << 20);
        byte[] buf = new byte[65536];
        int r;
        try (InputStream s = in) {
            while ((r = s.read(buf)) > 0) {
                if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                if (out.size() + r > PIECE_MAX) return null;
                out.write(buf, 0, r);
            }
        }
        return out.toByteArray();
    }
}
