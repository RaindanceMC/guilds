package de.raindancer.modules.guilds.store;

import de.raindancer.core.data.sql.Database;
import de.raindancer.core.data.sql.Dialect;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

/** A database that can be made to hang, as one across the network does, and knows which threads asked it. */
public final class PausableDatabase implements Database {

    private final Database inner;
    private final List<Thread> asked = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch gate = new CountDownLatch(0);
    private volatile CountDownLatch reached = new CountDownLatch(0);

    public PausableDatabase(Database inner) {
        this.inner = inner;
    }

    /** From now on everything asked waits until {@link #resume}. */
    public void pause() {
        reached = new CountDownLatch(1);
        gate = new CountDownLatch(1);
    }

    /** Until somebody is waiting for the paused database. */
    public void awaitSomebodyWaiting() throws InterruptedException {
        reached.await();
    }

    public void resume() {
        gate.countDown();
    }

    public void forgetWhoAsked() {
        asked.clear();
    }

    public boolean wasAskedBy(Thread thread) {
        return asked.contains(thread);
    }

    private void pass() {
        asked.add(Thread.currentThread());
        reached.countDown();
        try {
            gate.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean write(Work work) {
        pass();
        return inner.write(work);
    }

    @Override
    public <T> Optional<T> read(Query<T> query) {
        pass();
        return inner.read(query);
    }

    @Override
    public int version() {
        return inner.version();
    }

    @Override
    public boolean isUsable() {
        return inner.isUsable();
    }

    @Override
    public Path file() {
        return inner.file();
    }

    @Override
    public String describe() {
        return inner.describe();
    }

    @Override
    public Dialect dialect() {
        return inner.dialect();
    }

    @Override
    public int workOnServerThread() {
        return inner.workOnServerThread();
    }

    @Override
    public void close() {
        resume();
        inner.close();
    }
}
