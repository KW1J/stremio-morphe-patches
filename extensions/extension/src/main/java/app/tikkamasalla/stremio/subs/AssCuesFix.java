package app.tikkamasalla.stremio.subs;

import android.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ExoPlayer libass CUES-mode parser hook. Stock parses every ASS event by calling
 * AssRender.renderFrame(), which renders the render's *currently selected* track. A sideloaded
 * .ass file is parsed once at load time, usually before the render track has been switched to it,
 * so every cue comes out empty. While one parser runs (under a global lock) point the render at the
 * parser's own AssTrack, then restore the previous track before returning.
 * No-op for non-CUES (overlay) modes and never throws.
 */
public final class AssCuesFix {
    private static final String TAG = "AssCuesFix";
    private static final String ASS_TRACK = "io.github.peerless2012.ass.AssTrack";
    private static final String ASS_RENDER = "io.github.peerless2012.ass.AssRender";
    private static final String CUES = "CUES";
    private static final long LOCK_TIMEOUT_MS = 1000L;
    private static volatile boolean lockBroken;
    private static final int DEBUG_LOG_LIMIT = 20;

    private static final ReentrantLock LOCK = new ReentrantLock(true);
    private static final ThreadLocal<State> STATE = new ThreadLocal<State>() {
        @Override
        protected State initialValue() {
            return new State();
        }
    };
    private static final ConcurrentHashMap<Class<?>, Info> CACHE = new ConcurrentHashMap<Class<?>, Info>();
    private static final Set<String> LOGGED_ONCE = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final AtomicInteger DEBUG_LOGS = new AtomicInteger();

    private AssCuesFix() {}

    private static final class State {
        int depth;
        boolean locked;
        final ArrayDeque<Frame> frames = new ArrayDeque<Frame>();
    }

    private static final class Frame {
        boolean swapped;
        Info info;
        Object render;
        Object previousTrack;
    }

    private static final class Info {
        Throwable error;
        Field ownTrackField;
        Field lqField;
        Field modeField;
        Field renderField;
        Field renderTrackField;
        Field chunkFlagField;
        boolean hasChunkFlag;
        Method setTrackMethod;
        Method getEventsMethod;
    }

    private static Field accessible(Field f) {
        f.setAccessible(true);
        return f;
    }

    private static boolean hasRenderField(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && ASS_RENDER.equals(f.getType().getName())) return true;
            }
        }
        return false;
    }

    private static boolean hasCuesConstant(Class<?> type) {
        if (!type.isEnum()) return false;
        Object[] constants = type.getEnumConstants();
        if (constants == null) return false;
        for (Object c : constants) {
            if (c instanceof Enum && CUES.equals(((Enum<?>) c).name())) return true;
        }
        return false;
    }

    private static Info resolve(Class<?> parser) throws Exception {
        Field ownTrack = null;
        Field lq = null;
        Field chunkFlag = null;
        for (Class<?> c = parser; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                String typeName = f.getType().getName();
                if (ownTrack == null && ASS_TRACK.equals(typeName)) ownTrack = f;
                if (chunkFlag == null && f.getType() == Boolean.TYPE) chunkFlag = f;
                if (lq == null && !f.getType().isPrimitive() && !typeName.startsWith("[")
                        && !ASS_TRACK.equals(typeName) && hasRenderField(f.getType())) {
                    lq = f;
                }
            }
        }
        if (ownTrack == null) throw new NoSuchFieldException("AssTrack field on " + parser.getName());
        if (lq == null) throw new NoSuchFieldException("lq field on " + parser.getName());

        Class<?> lqClass = lq.getType();
        Field render = null;
        Field mode = null;
        for (Class<?> c = lqClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (render == null && ASS_RENDER.equals(f.getType().getName())) render = f;
                if (mode == null && hasCuesConstant(f.getType())) mode = f;
            }
        }
        if (render == null) throw new NoSuchFieldException("AssRender field on " + lqClass.getName());
        if (mode == null) throw new NoSuchFieldException("mode enum field on " + lqClass.getName());

        Class<?> renderClass = render.getType();
        Field renderTrack = null;
        for (Class<?> c = renderClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                renderTrack = c.getDeclaredField("track");
                break;
            } catch (NoSuchFieldException ignored) {
                // keep walking
            }
        }
        if (renderTrack == null) throw new NoSuchFieldException("track field on " + renderClass.getName());

        Method setTrack = null;
        for (Method m : renderClass.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("setTrack") && p.length == 1 && ASS_TRACK.equals(p[0].getName())) {
                setTrack = m;
                break;
            }
        }
        if (setTrack == null) throw new NoSuchMethodException("setTrack on " + renderClass.getName());

        Method getEvents = ownTrack.getType().getMethod("getEvents");

        Info info = new Info();
        info.ownTrackField = accessible(ownTrack);
        info.lqField = accessible(lq);
        info.modeField = accessible(mode);
        info.renderField = accessible(render);
        info.renderTrackField = accessible(renderTrack);
        if (chunkFlag != null) {
            info.chunkFlagField = accessible(chunkFlag);
            info.hasChunkFlag = true;
        }
        info.setTrackMethod = setTrack;
        info.getEventsMethod = getEvents;
        return info;
    }

    private static Info info(Class<?> parser) throws Exception {
        Info info = CACHE.get(parser);
        if (info == null) {
            synchronized (CACHE) {
                info = CACHE.get(parser);
                if (info == null) {
                    try {
                        info = resolve(parser);
                    } catch (Throwable t) {
                        info = new Info();
                        info.error = t;
                    }
                    CACHE.put(parser, info);
                }
            }
        }
        if (info.error != null) throw new Exception("reflection resolve failed", info.error);
        return info;
    }

    private static void logOnce(String kind, String message, Throwable t) {
        if (LOGGED_ONCE.add(kind)) {
            if (t != null) Log.w(TAG, message, t);
            else Log.w(TAG, message);
        }
    }

    private static void debugLog(Class<?> parserClass, Info info, Object ownTrack, boolean trackDifferent) {
        if (DEBUG_LOGS.incrementAndGet() > DEBUG_LOG_LIMIT) return;
        int events = -1;
        try {
            Object arr = info.getEventsMethod.invoke(ownTrack);
            if (arr != null) events = Array.getLength(arr);
        } catch (Throwable ignored) {
            // diagnostic only
        }
        Log.i(TAG, "enter " + parserClass.getName() + " events=" + events
                + " renderTrackDifferent=" + trackDifferent);
    }

    public static void enter(Object parser) {
        if (parser == null) return;
        State state = STATE.get();
        boolean outer = state.depth == 0;
        if (outer && lockBroken) {
            state.locked = false;
        } else if (outer) {
            boolean acquired = false;
            try {
                acquired = LOCK.tryLock(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            state.locked = acquired;
            if (!acquired) {
                // A parse that threw before exit() could hold the lock forever: stop serializing (stock behaviour)
                // instead of stalling every later subtitle chunk for the timeout.
                lockBroken = true;
                logOnce("lock-timeout", "could not serialize ASS parse within 1s; fix disabled", null);
            }
        }
        state.depth++;
        Frame frame = null;
        try {
            Info info = info(parser.getClass());
            Object lq = info.lqField.get(parser);
            boolean cues = false;
            Object render = null;
            if (lq != null) {
                Object mode = info.modeField.get(lq);
                cues = mode instanceof Enum ? CUES.equals(((Enum<?>) mode).name()) : CUES.equals(String.valueOf(mode));
                render = info.renderField.get(lq);
            }
            Object ownTrack = info.ownTrackField.get(parser);
            Object previous = render != null ? info.renderTrackField.get(render) : null;
            boolean different = previous != ownTrack;
            boolean oneShot = info.hasChunkFlag && !info.chunkFlagField.getBoolean(parser);
            if (oneShot && ownTrack != null) {
                debugLog(parser.getClass(), info, ownTrack, different);
            }
            if (cues && render != null && ownTrack != null && state.locked) {
                info.setTrackMethod.invoke(render, ownTrack);
                frame = new Frame();
                frame.swapped = true;
                frame.info = info;
                frame.render = render;
                frame.previousTrack = previous;
            }
        } catch (Throwable t) {
            logOnce("enter:" + t.getClass().getName(), "enter failed", t);
        }
        if (frame == null) frame = new Frame();
        state.frames.push(frame);
    }

    public static void exit(Object parser) {
        try {
            State state = STATE.get();
            Frame frame = state.frames.poll();
            if (frame != null && frame.swapped) {
                try {
                    frame.info.setTrackMethod.invoke(frame.render, new Object[] { frame.previousTrack });
                } catch (Throwable t) {
                    logOnce("restore:" + t.getClass().getName(), "restore track failed", t);
                    try {
                        frame.info.renderTrackField.set(frame.render, frame.previousTrack);
                    } catch (Throwable t2) {
                        logOnce("restore-field:" + t2.getClass().getName(), "restore track field failed", t2);
                    }
                }
            }
            if (state.depth > 0) state.depth--;
            if (state.depth == 0 && state.locked) {
                try {
                    LOCK.unlock();
                } catch (Throwable t) {
                    logOnce("unlock:" + t.getClass().getName(), "unlock failed", t);
                }
                state.locked = false;
            }
        } catch (Throwable t) {
            logOnce("exit:" + t.getClass().getName(), "exit failed", t);
        }
    }
}
