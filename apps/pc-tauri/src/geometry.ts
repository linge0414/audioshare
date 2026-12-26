export type Side = "left" | "right";
export type Rect = { x: number; y: number; width: number; height: number };
export type WorkArea = { position: { x: number; y: number }; size: { width: number; height: number } };

// Tauri reports positions and work areas in physical pixels, including negative coordinates.
export function edgeOf(rect: Rect, area: WorkArea, scale: number): Side | null {
  const left = rect.x - area.position.x;
  const right = area.position.x + area.size.width - rect.x - rect.width;
  const near = (distance: number) => distance <= 16 * scale && distance >= -Math.min(rect.width / 2, 88 * scale);
  if (near(left) && near(right)) return null;
  return near(left) ? "left" : near(right) ? "right" : null;
}

export function fitWindow(rect: Rect, area: WorkArea, side: Side | null = null): Rect {
  const width = Math.min(rect.width, area.size.width);
  const height = Math.min(rect.height, area.size.height);
  const right = area.position.x + area.size.width - width;
  const bottom = area.position.y + area.size.height - height;
  return {
    width, height,
    x: side === "left" ? area.position.x : side === "right" ? right :
      Math.max(area.position.x, Math.min(rect.x, right)),
    y: Math.max(area.position.y, Math.min(rect.y, bottom)),
  };
}

export function compactBounds(rect: Rect, area: WorkArea, scale: number, side: Side | null, folded: boolean) {
  const width = Math.round((folded ? 46 : 326) * scale);
  const height = Math.round((folded ? 108 : 68) * scale);
  const y = side ? Math.round(rect.y + (rect.height - height) / 2) : rect.y;
  return fitWindow({ x: rect.x, y, width, height }, area, side);
}
