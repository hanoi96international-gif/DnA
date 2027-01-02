import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.LongByReference;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Das zweite Programm neben {@code WindowsSoundTest}: Es misst von außen, damit das Messen die App nicht aufhält.
 *
 * Auf jedem Rechenkern sieht ein Faden jede Millisekunde auf die Uhr („Kern von bis“, ns). Und sobald ihm der Test sagt, wo steht, seit wann der Faden der Oberfläche an einer Aufgabe ist
 * („Programm Faden Adresse“), sieht es bei jeder über 6 ms nach, worauf er wartet: was Windows als Grund nennt, seine Aufrufkette und was die anderen Fäden der App gerade aufhält
 * („O Zeit Text“).
 */
public class Witness {
    public interface Kernel32 extends Library {
        Pointer GetCurrentThread();
        Pointer SetThreadAffinityMask(Pointer thread, Pointer cores);
        boolean SetThreadPriority(Pointer thread, int level);
    }

    private static final Kernel32 KERNEL = Native.load("kernel32", Kernel32.class);
    private static final String[] STATES = {"neu", "bereit", "rechnet", "gleich dran", "beendet", "wartet", "im Übergang", "bereit ohne Kern", "Gate", "wartet auf Speicher der App"};
    private static final String[] REASONS = {"Executive", "FreePage", "PageIn", "PoolAllocation", "DelayExecution", "Suspended", "UserRequest", "WrExecutive", "WrFreePage", "WrPageIn",
        "WrPoolAllocation", "WrDelayExecution", "WrSuspended", "WrUserRequest", "WrEventPair", "WrQueue", "WrLpcReceive", "WrLpcReply", "WrVirtualMemory", "WrPageOut", "WrRendezvous", "WrKeyedEvent",
        "WrTerminated", "WrProcessInSwap", "WrCpuRateControl", "WrCalloutStack", "WrKernel", "WrResource", "WrPushLock", "WrMutex", "WrQuantumEnd", "WrDispatchInt", "WrPreempted", "WrYieldExecution",
        "WrFastMutex", "WrGuardedMutex", "WrRundown", "WrAlertByThreadId", "WrDeferredPreempt", "WrPhysicalFault"};
    /** So wartet, wer nichts zu tun hat. */
    private static final List<Integer> IDLE = List.of(4, 6, 11, 13, 15, 16, 37);

    private static synchronized void say(String line) {
        System.out.println(line);
        System.out.flush();
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"));
        Thread input = new Thread(() -> {
            Watch watch = null;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in))) {
                for (String line; (line = in.readLine()) != null; ) {
                    String[] p = line.trim().split(" ");
                    int thread = Integer.parseInt(p[1]);
                    if (watch != null && watch.tid == thread) {
                        watch.since = Pointer.createConstant(Long.parseLong(p[2]));
                        say("O 0 bereit");
                        continue;
                    }
                    if (watch != null) watch.on = false;
                    watch = new Watch(Integer.parseInt(p[0]), thread, Long.parseLong(p[2]));
                    watch.start();
                }
            } catch (Throwable e) {
                say("O 0 geht nicht: " + e);
            }
            System.exit(0);
        });
        input.setDaemon(true);
        int cores = Runtime.getRuntime().availableProcessors();
        CountDownLatch ready = new CountDownLatch(cores);
        for (int i = 0; i < cores; i++) {
            int core = i;
            new Thread(() -> {
                if (KERNEL.SetThreadAffinityMask(KERNEL.GetCurrentThread(), Pointer.createConstant(1L << core)) == null || !KERNEL.SetThreadPriority(KERNEL.GetCurrentThread(), 15)) {
                    say("Kern " + core + " geht nicht");
                    System.exit(1);
                }
                ready.countDown();
                long last = System.nanoTime();
                while (nap()) {
                    long now = System.nanoTime();
                    if (now - last > 6_000_000) say(core + " " + last + " " + now);
                    last = System.nanoTime();
                }
            }).start();
        }
        ready.await();
        say("" + System.nanoTime());
        input.start();
    }

    private static boolean nap() {
        try {
            Thread.sleep(1);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private static class Watch extends Thread {
        private final int pid, tid;
        volatile Pointer since;
        volatile boolean on = true;
        /** So oft noch nachsehen, was alle Fäden der App tun. */
        private int whole = 6;
        private final NativeLibrary kernel = NativeLibrary.getInstance("kernel32"), help = NativeLibrary.getInstance("dbghelp");
        private final Function read = kernel.getFunction("ReadProcessMemory"), query = NativeLibrary.getInstance("ntdll").getFunction("NtQuerySystemInformation");
        private final Pointer process, thread;
        private final Memory all = new Memory(8 << 20), stack = new Memory(16384), eight = new Memory(8), symbol = new Memory(88 + 512), record = new Memory(1232 + 16);
        private final List<long[]> modules = new ArrayList<>();
        private final List<String> moduleNames = new ArrayList<>();
        private final Map<Integer, String> names = new HashMap<>();

        Watch(int pid, int tid, long address) {
            this.pid = pid;
            this.tid = tid;
            since = Pointer.createConstant(address);
            process = kernel.getFunction("OpenProcess").invokePointer(new Object[]{0x0410, 0, pid});
            thread = kernel.getFunction("OpenThread").invokePointer(new Object[]{0x0048, 0, tid});
            if (process == null || thread == null) throw new IllegalStateException("kein Zugriff auf die App");
            help.getFunction("SymSetOptions").invokeInt(new Object[]{0x6});
            if (help.getFunction("SymInitialize").invokeInt(new Object[]{process, null, 1}) == 0) throw new IllegalStateException("keine Namen");
            setDaemon(true);
            setPriority(MAX_PRIORITY);
        }

        @Override
        public void run() {
            // Alle Bibliotheken und Namen gleich jetzt: Das dauert eine halbe Sekunde.
            learn();
            for (long[] module : modules) place(module[0] + 0x1000);
            look(true);
            KERNEL.SetThreadPriority(KERNEL.GetCurrentThread(), 15);
            say("O 0 bereit");
            long seen = 0, next = 0;
            int count = 0;
            while (on && nap()) {
                if (read(since, eight, 8) == 0) return;
                long from = eight.getLong(0);
                if (from == 0) continue;
                if (from != seen) {
                    seen = from;
                    next = from + 6_000_000;
                    count = 0;
                }
                if (System.nanoTime() < next || count >= 8) continue;
                count++;
                long now = System.nanoTime();
                try {
                    say("O " + now + " " + look(count == 3 && whole-- > 0));
                } catch (Throwable e) {
                    say("O " + now + " geht nicht: " + e);
                }
                next = now + 8_000_000;
            }
        }

        private int read(Pointer from, Memory to, int bytes) {
            return read.invokeInt(new Object[]{process, from, to, (long) bytes, null});
        }

        /** [all] = auch, wo die anderen Fäden der App stehen. */
        private String look(boolean all) {
            long from = System.nanoTime();
            StringBuilder others = new StringBuilder();
            List<Integer> ids = new ArrayList<>();
            String own = states(others, ids);
            StringBuilder text = new StringBuilder(own + ", Kette " + chain(thread, 24) + (others.length() > 0 ? "; sonst" + others : ""));
            if (all) for (int id : ids) {
                Pointer one = kernel.getFunction("OpenThread").invokePointer(new Object[]{0x0048, 0, id});
                if (one == null) continue;
                text.append(" ## ").append(name(id)).append(' ').append(chain(one, 12));
                kernel.getFunction("CloseHandle").invokeInt(new Object[]{one});
            }
            return text + " [nachgesehen in " + (System.nanoTime() - from) / 100_000 / 10.0 + " ms]";
        }

        /** Was Windows über den Faden sagt, in [others], was von der App sonst nicht einfach auf Arbeit wartet, und in [ids] alle anderen. */
        private String states(StringBuilder others, List<Integer> ids) {
            IntByReference size = new IntByReference();
            int result = query.invokeInt(new Object[]{5, all, (int) all.size(), size});
            if (result != 0) return "Windows sagt nichts (0x" + Integer.toHexString(result) + ")";
            String own = "nicht gefunden";
            for (long at = 0; ; ) {
                if (all.getLong(at + 0x50) == pid) {
                    int threads = all.getInt(at + 4);
                    for (int i = 0; i < threads; i++) {
                        long one = at + 0x100 + i * 0x50L;
                        int id = (int) all.getLong(one + 0x30), state = all.getInt(one + 0x44), reason = all.getInt(one + 0x48);
                        String text = STATES[Math.min(state, STATES.length - 1)] + (state == 5 ? " (" + (reason < REASONS.length ? REASONS[reason] : "" + reason) + ")" : "");
                        if (id != tid) ids.add(id);
                        if (id == tid) own = text + ", Vorrang " + all.getInt(one + 0x38) + ", " + all.getInt(one + 0x40) + " Wechsel";
                        else if (state != 5 || !IDLE.contains(reason)) others.append(' ').append(name(id)).append(' ').append(text).append(',');
                    }
                    own += ", von der Platte geholt " + Integer.toUnsignedLong(all.getInt(at + 0x10)) + ", im Speicher " + (all.getLong(at + 0x90) >> 20) + " MB";
                }
                int step = all.getInt(at);
                if (step == 0) return own;
                at += step;
            }
        }

        private String name(int id) {
            return names.computeIfAbsent(id, n -> {
                Pointer one = kernel.getFunction("OpenThread").invokePointer(new Object[]{0x0800, 0, n});
                if (one == null) return "" + n;
                com.sun.jna.ptr.PointerByReference text = new com.sun.jna.ptr.PointerByReference();
                int result = kernel.getFunction("GetThreadDescription").invokeInt(new Object[]{one, text});
                kernel.getFunction("CloseHandle").invokeInt(new Object[]{one});
                String found = result < 0 || text.getValue() == null ? "" : text.getValue().getWideString(0);
                return found.isEmpty() ? "" + n : "„" + found + "“";
            });
        }

        /** Wo der Faden [of] steht, und von dort zurück, was ihn aufrief: jede Stelle auf seinem Stapel, vor der ein Aufruf steht, höchstens [most]. */
        private String chain(Pointer of, int most) {
            long asked = System.nanoTime();
            Pointer context = record.share((16 - Pointer.nativeValue(record) % 16) % 16);
            context.clear(1232);
            context.setInt(0x30, 0x100003);
            // Wer gerade in Windows selbst festhängt, antwortet erst danach: Auch das sagt etwas.
            if (kernel.getFunction("GetThreadContext").invokeInt(new Object[]{of, context}) == 0) return "unbekannt";
            double ms = (System.nanoTime() - asked) / 100_000 / 10.0;
            List<String> found = new ArrayList<>();
            found.add((ms > 1 ? "(Antwort nach " + ms + " ms) " : "") + place(context.getLong(0xF8)));
            // Seite für Seite: Hinter dem Ende des Stapels ist nichts mehr, und Windows gibt dann auch das davor nicht heraus.
            long top = context.getLong(0x98);
            int size = 0;
            while (size < stack.size()) {
                int part = (int) Math.min(stack.size() - size, 4096 - (top + size) % 4096);
                if (read.invokeInt(new Object[]{process, new Pointer(top + size), stack.share(size), (long) part, null}) == 0) break;
                size += part;
            }
            for (long i = 0; i + 8 <= size && found.size() < most; i += 8) {
                long back = stack.getLong(i);
                if (module(back) < 0 || read(new Pointer(back - 8), eight, 8) == 0) continue;
                byte[] before = eight.getByteArray(0, 8);
                boolean call = before[3] == (byte) 0xE8 || indirect(before, 6) || indirect(before, 5) || indirect(before, 2) || indirect(before, 1) || indirect(before, 4);
                if (call) found.add(place(back));
            }
            return String.join(" < ", found);
        }

        private boolean indirect(byte[] code, int at) {
            return code[at] == (byte) 0xFF && (code[at + 1] >> 3 & 7) == 2;
        }

        private void learn() {
            help.getFunction("SymRefreshModuleList").invokeInt(new Object[]{process});
            Memory list = new Memory(8 * 1024), info = new Memory(24), name = new Memory(1024);
            IntByReference bytes = new IntByReference();
            if (kernel.getFunction("K32EnumProcessModules").invokeInt(new Object[]{process, list, (int) list.size(), bytes}) == 0) return;
            for (int i = 0; i < bytes.getValue() / 8; i++) {
                Pointer module = list.getPointer(8L * i);
                if (kernel.getFunction("K32GetModuleInformation").invokeInt(new Object[]{process, module, info, 24}) == 0) continue;
                name.clear();
                kernel.getFunction("K32GetModuleBaseNameW").invokeInt(new Object[]{process, module, name, 512});
                modules.add(new long[]{info.getLong(0), info.getLong(0) + Integer.toUnsignedLong(info.getInt(8))});
                moduleNames.add(name.getWideString(0));
            }
        }

        private int module(long address) {
            for (int i = 0; i < modules.size(); i++) if (address >= modules.get(i)[0] && address < modules.get(i)[1]) return i;
            return -1;
        }

        private String place(long address) {
            int module = module(address);
            if (module < 0) return "Java oder unbekannt";
            symbol.clear();
            symbol.setInt(0, 88);
            symbol.setInt(80, 500);
            LongByReference off = new LongByReference();
            String name = help.getFunction("SymFromAddr").invokeInt(new Object[]{process, address, off, symbol}) == 0 ? "?" : symbol.getString(84) + "+" + Long.toHexString(off.getValue());
            return moduleNames.get(module) + "+" + Long.toHexString(address - modules.get(module)[0]) + "!" + name;
        }
    }
}
