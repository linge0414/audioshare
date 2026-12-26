import { useCallback, useEffect, useRef, useState } from "react";
import { invoke, isTauri } from "@tauri-apps/api/core";
import { currentMonitor, LogicalSize, PhysicalPosition, PhysicalSize, type Window } from "@tauri-apps/api/window";
import { compactBounds, edgeOf, fitWindow, type Rect, type Side } from "./geometry";

type Mode = "full" | "mini" | "folded";
type Layout = { mode: Mode; side: Side | null };
const full: Layout = { mode: "full", side: null };

// setSize uses client pixels. Even frameless Win32 windows can have invisible
// resize borders, so outerSize cannot be round-tripped through setSize.
async function bounds(win: Window): Promise<Rect> {
  const [p, s] = await Promise.all([win.innerPosition(), win.innerSize()]);
  return { x: p.x, y: p.y, width: s.width, height: s.height };
}

export function useWindowLayout(win: Window, report: (message: string) => void) {
  const [layout, setLayout] = useState<Layout>(full);
  const [pinned, setPinned] = useState(false);
  const [autoDock, setAutoDock] = useState(() => localStorage.getItem("as_edge_dock") !== "false");
  const [miniOnMinimize, setMiniOnMinimize] = useState(() => localStorage.getItem("as_mini_minimize") === "true");
  const saved = useRef<{ rect: Rect; scale: number } | null>(null);
  const changing = useRef(false);
  const timer = useRef<number | undefined>(undefined);
  const cancelFold = useCallback(() => window.clearTimeout(timer.current), []);

  const change = useCallback(async (mode: Mode, side: Side | null = null) => {
    cancelFold();
    if (changing.current) return;
    changing.current = true;
    try {
      if (await win.isMinimized()) await win.unminimize();
      if (await win.isMaximized()) await win.unmaximize();
      const [monitor, rect] = await Promise.all([currentMonitor(), bounds(win)]);
      if (!monitor) return;
      const { workArea, scaleFactor: scale } = monitor;
      if (mode !== "full" && !saved.current) saved.current = { rect, scale };
      const previous = saved.current;
      const original = previous ? {
        ...previous.rect,
        width: Math.round(previous.rect.width * scale / previous.scale),
        height: Math.round(previous.rect.height * scale / previous.scale),
      } : rect;
      const target = mode === "full"
        ? fitWindow(original, workArea)
        : compactBounds(rect, workArea, scale, side, mode === "folded");

      if (mode === "full") await win.setResizable(true);
      await win.setMinSize(new LogicalSize(mode === "full" ? 280 : 44, 64));
      await win.setSize(new PhysicalSize(target.width, target.height));
      if (mode !== "full") await win.setResizable(false);
      const [inner, outer] = await Promise.all([win.innerPosition(), win.outerPosition()]);
      await win.setPosition(new PhysicalPosition(
        target.x - (inner.x - outer.x), target.y - (inner.y - outer.y),
      ));
      await win.setAlwaysOnTop(mode !== "full" || pinned);
      if (mode === "full") saved.current = null;
      setLayout({ mode, side });
    } catch (error) {
      // Always leave a usable window if a native transition fails.
      const restore = saved.current?.rect;
      await win.setResizable(true).catch(() => {});
      await win.setMinSize(new LogicalSize(280, 64)).catch(() => {});
      if (restore) {
        await win.setSize(new PhysicalSize(restore.width, restore.height)).catch(() => {});
        await win.setPosition(new PhysicalPosition(restore.x, restore.y)).catch(() => {});
      }
      await win.setAlwaysOnTop(pinned).catch(() => {});
      saved.current = null;
      setLayout(full);
      report(String(error));
    } finally {
      changing.current = false;
    }
  }, [win, pinned, report, cancelFold]);

  useEffect(() => {
    if (!isTauri()) return;
    let disposed = false;
    let drag = false;
    let moved = false;
    let wait: number;
    let revision = 0;
    function arm(event: MouseEvent) {
      if (event.button !== 0 || !(event.target instanceof Element) ||
          !event.target.hasAttribute("data-tauri-drag-region")) return;
      cancelFold();
      drag = true;
      moved = false;
      schedule();
    }
    function schedule() {
      window.clearTimeout(wait);
      const ticket = ++revision;
      wait = window.setTimeout(async () => {
        try {
          // Never resize during a native move loop, even when the user pauses at an edge.
          if (await invoke<boolean>("window_drag_held")) {
            if (!disposed && revision === ticket) schedule();
            return;
          }
          if (disposed || revision !== ticket) return;
          drag = false;
          if (!moved || changing.current || await win.isMinimized() || await win.isMaximized()) return;
          const [monitor, rect] = await Promise.all([currentMonitor(), bounds(win)]);
          if (!monitor || disposed || revision !== ticket) return;
          const side = autoDock ? edgeOf(rect, monitor.workArea, monitor.scaleFactor) : null;
          if (side) await change("folded", side);
          else if (layout.side) await change("mini");
        } catch (error) {
          drag = false;
          if (!disposed) report(String(error));
        }
      }, 140);
    }
    window.addEventListener("mousedown", arm, true);
    const subscriptions = [
      win.onMoved(() => {
        if (drag && !changing.current) { moved = true; schedule(); }
      }),
      win.listen("restore-main", () => {
        if (layout.mode !== "full") void change("full");
      }),
    ];
    return () => {
      disposed = true;
      cancelFold();
      window.clearTimeout(wait);
      window.removeEventListener("mousedown", arm, true);
      subscriptions.forEach(p => void p.then(unlisten => unlisten()).catch(() => {}));
    };
  }, [win, autoDock, change, layout, report, cancelFold]);

  useEffect(() => {
    if (layout.mode === "full") return;
    const restore = (event: KeyboardEvent) => {
      if (event.key === "Escape") void change("full");
    };
    window.addEventListener("keydown", restore);
    return () => window.removeEventListener("keydown", restore);
  }, [layout.mode, change]);

  const enter = () => {
    cancelFold();
    if (layout.mode === "folded") {
      timer.current = window.setTimeout(() => void change("mini", layout.side), 220);
    }
  };
  const leave = () => {
    cancelFold();
    if (layout.mode === "mini" && layout.side) {
      timer.current = window.setTimeout(() => void change("folded", layout.side), 850);
    }
  };
  return {
    ...layout, enter, leave, change, pinned, autoDock, miniOnMinimize,
    togglePin: async () => {
      try { await win.setAlwaysOnTop(!pinned); setPinned(!pinned); }
      catch (error) { report(String(error)); }
    },
    setDock: (enabled: boolean) => {
      localStorage.setItem("as_edge_dock", String(enabled));
      setAutoDock(enabled);
    },
    setMinimize: (enabled: boolean) => {
      localStorage.setItem("as_mini_minimize", String(enabled));
      setMiniOnMinimize(enabled);
    },
  };
}
