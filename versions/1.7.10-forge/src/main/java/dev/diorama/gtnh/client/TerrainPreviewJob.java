package dev.diorama.gtnh.client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import dev.diorama.bake.TileImage;
import dev.diorama.bake.TileKey;
import dev.diorama.gtnh.capture.PreviewTileStore;
import dev.diorama.gtnh.capture.TerrainMetrics;
import dev.diorama.gtnh.capture.TerrainPreview;

/** Single detached worker slot for bake, restore and separately accepted writes. */
public final class TerrainPreviewJob implements AutoCloseable {

    private static volatile int configuredWorkers;
    private static Thread busy;
    private static final List<Thread> detailWorkers = new ArrayList<>();
    private Supplier<TerrainPreviewFrame> task;
    private final boolean acceptedWrite;
    private final Thread thread;
    private long submittedAt;
    private TerrainPreviewFrame frame;
    private String failure;
    private boolean done;
    private boolean discarded;

    private TerrainPreviewJob(Supplier<TerrainPreviewFrame> task, boolean acceptedWrite) {
        this.task = task;
        this.acceptedWrite = acceptedWrite;
        this.thread = new Thread(this::run, "Diorama-terrain-preview");
        this.thread.setDaemon(true);
    }

    static @Nullable TerrainPreviewJob start(TileKey key, TerrainPreview.@Nullable Work work,
        @Nullable PreviewTileStore store, @Nullable TerrainPreviewFrame previous) {
        Objects.requireNonNull(key, "key");
        if (work != null && !key.equals(work.key())) throw new IllegalArgumentException("Preview work key mismatch");
        return startTask(() -> {
            TileImage image = work == null ? null : measured(TerrainMetrics.Phase.MAP_BAKE, work::bake);
            return TerrainPreviewFrame.assemble(key, image, store, previous);
        });
    }

    /** HUD requests just L0; it does not build/restore an overview or write storage. */
    static @Nullable TerrainPreviewJob startDetail(TerrainPreview.Work work, int @Nullable [] history) {
        return startParallel(() -> detailFrame(() -> work.bakeDetail(history)), workerLimit());
    }

    static @Nullable TerrainPreviewJob startCoarse(TerrainPreview.Work work, int @Nullable [] history) {
        return startCoarse(work, history, 0, () -> null);
    }

    static @Nullable TerrainPreviewJob startCoarse(TerrainPreview.Work work, int @Nullable [] history,
        int stride, Supplier<int @Nullable []> accelerator) {
        return startParallel(() -> detailFrame(() -> {
            int[] gpu = accelerator.get();
            return PreviewTileStore.retain(null, gpu) == null ? (stride == 0 ? work.bakeCoarse(history) : work.bakeCoarse(history, stride)) : PreviewTileStore.retain(gpu, history);
        }), workerLimit());
    }

    static @Nullable TerrainPreviewJob startResidentCoarse(TerrainPreview.Work work,int stride,
        java.util.function.IntSupplier accelerator){
        return startParallel(()->{
            int ticket=accelerator.getAsInt();
            if(ticket>0)return new TerrainPreviewFrame(null,null,null,false,false,ticket);
            return detailFrame(()->work.bakeCoarse(null,stride));
        },workerLimit());
    }

    static @Nullable TerrainPreviewJob startHighResolution(TerrainPreview.Work work) {
        return startParallel(() -> detailFrame(work::bakeHighResolution), workerLimit());
    }

    static @Nullable TerrainPreviewJob startRefined(TerrainPreview.Work work, int @Nullable [] history,
        @Nullable BitSet patches) {
        return startRefined(work,history,patches,() -> null);
    }

    static @Nullable TerrainPreviewJob startRefined(TerrainPreview.Work work, int @Nullable [] history,
        @Nullable BitSet patches, Supplier<int @Nullable []> accelerator) {
        BitSet detached = patches == null ? null : (BitSet) patches.clone();
        return startParallel(() -> {
            if (detached == null && !work.key().isCave()) {
                int[] accelerated = measured(TerrainMetrics.Phase.HUD_BAKE,accelerator);
                if (PreviewTileStore.retain(null, accelerated) != null)
                    return new TerrainPreviewFrame(PreviewTileStore.retain(history, accelerated),null,null,false,true);
            }
            return detailFrame(() -> detached == null ? work.bakeDetail(history,true)
                : work.bakeDetailPatches(Objects.requireNonNull(history),detached,true));
        },workerLimit());
    }

    /** The client retains its own mask for upload; the worker gets an independent copy. */
    static @Nullable TerrainPreviewJob startDetailPatches(TerrainPreview.Work work, int[] history, BitSet patches) {
        BitSet detached = (BitSet) patches.clone();
        return startParallel(() -> detailFrame(() -> work.bakeDetailPatches(history, detached)), workerLimit());
    }

    static void setWorkerLimit(int count) { configuredWorkers = Math.max(1, Math.min(12, count)); }

    static int workerLimit() {
        if (configuredWorkers > 0) return configuredWorkers;
        int recommended = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 4));
        return Math.max(1, Math.min(12, Integer.getInteger("diorama.bakeWorkers", recommended)));
    }

    static synchronized int availableDetailSlots() {
        pruneWorkers();
        return Math.max(0, workerLimit() - detailWorkers.size());
    }

    private static void pruneWorkers() {
        detailWorkers.removeIf(thread -> !thread.isAlive());
    }

    /** Independent bounded detail jobs, sharing only immutable snapshots and published looks. */
    static synchronized @Nullable TerrainPreviewJob startParallel(Supplier<TerrainPreviewFrame> task, int limit) {
        Objects.requireNonNull(task, "task");
        if (limit < 1 || limit > 12) throw new IllegalArgumentException("Invalid detail worker limit");
        pruneWorkers();
        if (detailWorkers.size() >= limit || (busy != null && busy.isAlive())) return null;
        TerrainPreviewJob job = new TerrainPreviewJob(task, false);
        detailWorkers.add(job.thread);
        try {
            if (TerrainMetrics.ENABLED) job.submittedAt = System.nanoTime();
            job.thread.setPriority(Thread.NORM_PRIORITY - 1);
            job.thread.start();
        } catch (RuntimeException | Error error) {
            detailWorkers.remove(job.thread);
            job.task = null;
            throw error;
        }
        return job;
    }

    private static TerrainPreviewFrame detailFrame(Supplier<int @Nullable []> bake) {
        return new TerrainPreviewFrame(measured(TerrainMetrics.Phase.HUD_BAKE, bake), null, null, false);
    }

    private static <T> T measured(TerrainMetrics.Phase phase, Supplier<T> bake) {
        if (!TerrainMetrics.ENABLED) return bake.get();
        long started = System.nanoTime();
        try {
            return bake.get();
        } finally {
            TerrainMetrics.record(phase, System.nanoTime() - started);
        }
    }

    /** Call only after accepting the frame on the client thread under its epoch and refresh revision. */
    static @Nullable TerrainPreviewJob startSave(PreviewTileStore store, TileKey key, TerrainPreviewFrame accepted) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(key, "key");
        if (!accepted.needsSave()) throw new IllegalArgumentException("No fresh pixels to save");
        return startTask(() -> {
            try {
                accepted.save(store, key);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
            return null;
        }, true);
    }

    // Package-private injection only for pure latch-based probes, never native callbacks.
    static @Nullable TerrainPreviewJob startTask(Supplier<TerrainPreviewFrame> task) {
        return startTask(task, false);
    }

    private static synchronized @Nullable TerrainPreviewJob startTask(Supplier<TerrainPreviewFrame> task,
        boolean acceptedWrite) {
        Objects.requireNonNull(task, "task");
        pruneWorkers();
        if (isBusy() || !detailWorkers.isEmpty()) return null;
        TerrainPreviewJob job = new TerrainPreviewJob(task, acceptedWrite);
        busy = job.thread;
        try {
            if (TerrainMetrics.ENABLED) job.submittedAt = System.nanoTime();
            job.thread.start();
        } catch (RuntimeException | Error error) {
            job.task = null;
            busy = null;
            throw error;
        }
        return job;
    }

    public static synchronized boolean isBusy() {
        // Only a truly terminated thread frees the slot, not done/discard/interrupt.
        if (busy != null && !busy.isAlive()) busy = null;
        pruneWorkers();
        return busy != null || !detailWorkers.isEmpty();
    }

    private void run() {
        if (TerrainMetrics.ENABLED)
            TerrainMetrics.record(TerrainMetrics.Phase.WORKER_QUEUE_WAIT, System.nanoTime() - this.submittedAt);
        Supplier<TerrainPreviewFrame> input;
        synchronized (this) {
            input = this.task;
            this.task = null;
        }
        TerrainPreviewFrame output = null;
        String error = null;
        try {
            if (input != null) {
                output = input.get();
                if (!this.acceptedWrite) Objects.requireNonNull(output, "preview result");
            }
        } catch (Throwable failed) {
            error = failed.getClass()
                .getSimpleName();
        } finally {
            // The terminating daemon does not retain snapshots, Looks or exceptions.
            input = null;
            synchronized (this) {
                if (!this.discarded) {
                    this.frame = output;
                    this.failure = error;
                }
                this.task = null;
                this.done = true;
            }
        }
    }

    public synchronized boolean done() {
        return this.done && !this.thread.isAlive();
    }

    public synchronized String failure() {
        return this.failure;
    }

    public synchronized @Nullable TerrainPreviewFrame takeFrame() {
        TerrainPreviewFrame result = this.frame;
        this.frame = null;
        return result;
    }

    @Override
    public synchronized void close() {
        this.discarded = true;
        // Closing a screen cancels a speculative bake, not an already accepted commit.
        if (!this.acceptedWrite) this.task = null;
        this.frame = null;
        this.failure = null;
    }

    // Probe synchronization; no sleeps, no callback and no new scheduling surface.
    void awaitTermination() throws InterruptedException {
        this.thread.join(10000);
        if (this.thread.isAlive()) throw new IllegalStateException("Probe worker did not terminate");
    }

    synchronized boolean retainsInput() {
        return this.task != null;
    }
}
