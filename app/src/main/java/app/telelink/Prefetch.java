package app.telelink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Descarga por adelantado los trozos de un vídeo HLS y los guarda en memoria hasta que la tele
 * los pide. La tele no espera a que empiece cada descarga, y mientras la web vaya más rápida que
 * el vídeo el móvil acumula un colchón que aguanta los bajones de velocidad.
 */
final class Prefetch {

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

    /** Memoria máxima del colchón: con trozos de 6 MB son unos 8 trozos por delante. */
    private static final long BUDGET = 48L * 1024 * 1024;

    private static final int MIN_AHEAD = 2;
    private static final int MAX_AHEAD = 30;
    private static final int TRIES = 3;
    private static final long WAIT_MS = 45000;

    private final Bridge.Item item;
    private final List<String> urls;
    private final ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "telelink-prefetch");
        t.setDaemon(true);
        return t;
    });
    private final Map<Integer, Future<Piece>> pending = new HashMap<>();
    private long seenBytes;
    private int seenCount;
    private volatile boolean closed;

    Prefetch(Bridge.Item item, List<String> urls) {
        this.item = item;
        this.urls = urls;
    }

    int size() {
        return urls.size();
    }

    boolean closed() {
        return closed;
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
        Piece p;
        try {
            p = f.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new IOException("La web tarda demasiado en entregar un trozo del vídeo");
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            throw c instanceof IOException ? (IOException) c : new IOException(String.valueOf(c));
        } catch (InterruptedException | java.util.concurrent.CancellationException e) {
            return null;
        }
        synchronized (this) {
            seenBytes += p.data.length;
            seenCount++;
            window(i + 1);
        }
        return p;
    }

    synchronized void close() {
        closed = true;
        for (Future<Piece> f : pending.values()) f.cancel(true);
        pending.clear();
        pool.shutdownNow();
    }

    /** Cuántos trozos caben por delante sin pasar de BUDGET, según lo que pesan los ya bajados. */
    private int ahead() {
        if (seenCount == 0) return PARALLEL;
        long avg = Math.max(1, seenBytes / seenCount);
        return (int) Math.max(MIN_AHEAD, Math.min(MAX_AHEAD, BUDGET / avg));
    }

    /**
     * Deja encargados los trozos [from, from + ahead) y suelta los que quedan fuera, que sobran
     * tras un salto de la tele.
     */
    private void window(int from) {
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
            pending.put(k, pool.submit(() -> fetch(url)));
        }
    }

    private Piece fetch(String url) throws IOException {
        // Un corte de red se reintenta; un error HTTP de la web, no.
        IOException last = null;
        int code = 0;
        for (int t = 0; t < TRIES && !closed && code < 400; t++) {
            HttpURLConnection c = Bridge.open(item, url, null);
            try {
                code = c.getResponseCode();
                if (code < 400) {
                    byte[] data = readAll(c.getInputStream());
                    String path = c.getURL().getPath() == null ? "" : c.getURL().getPath();
                    return new Piece(data, c.getContentType(), path);
                }
            } catch (IOException e) {
                last = e;
            } finally {
                c.disconnect();
            }
        }
        if (code >= 400) throw new IOException("La web respondió HTTP " + code + " en un trozo del vídeo");
        throw last != null ? last : new IOException("descarga cancelada");
    }

    private byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[65536];
        int r;
        try (InputStream s = in) {
            while ((r = s.read(buf)) > 0) {
                if (closed) throw new IOException("descarga cancelada");
                out.write(buf, 0, r);
            }
        }
        return out.toByteArray();
    }
}
