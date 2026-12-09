import { useId, useState, type PointerEvent } from "react";
import { LinDoIcons } from "./LinDoIcons";
import { moveNavItem, navigationOrder, navLabels, type NavItem } from "../lib/customization";

const navIcons = {
  HOME: LinDoIcons.Home, DISCOVER: LinDoIcons.Compass, PUBLISH: LinDoIcons.Plus,
  MESSAGES: LinDoIcons.Bell, SEARCH: LinDoIcons.Search, PROFILE: LinDoIcons.User,
};

interface SortDrag {
  from: number;
  pointer: number;
  startY: number;
  height: number;
  offset: number;
}

export function NavigationOrderSettings({ saved, onChange }: {
  saved?: string[];
  onChange: (order: NavItem[]) => void;
}) {
  const summaryId = useId();
  const [expanded, setExpanded] = useState(false);
  const [drag, setDrag] = useState<SortDrag | null>(null);
  const order = navigationOrder(saved);
  const slot = drag ? drag.from + drag.offset / drag.height : -1;
  const preview = drag ? moveNavItem(order, drag.from, Math.round(slot)) : order;

  function offsetAt(e: PointerEvent, current: SortDrag) {
    return Math.max(-current.from * current.height, Math.min(
      (order.length - 1 - current.from) * current.height, e.clientY - current.startY
    ));
  }

  return <div className="lindo-custom-nav">
    <button type="button" className="lindo-custom-row lindo-custom-disclosure" aria-label="导航顺序" aria-describedby={summaryId} aria-expanded={expanded}
      onClick={() => { setDrag(null); setExpanded(!expanded); }}>
      <span>导航顺序</span>
      <span id={summaryId} className="lindo-custom-order-preview">
        {expanded ? "拖动排序" : order.map(id => navLabels[id]).join(" · ")}
      </span>
      {expanded ? <LinDoIcons.ChevronUp size={14} /> : <LinDoIcons.ChevronDown size={14} />}
    </button>
    {expanded && <ul aria-label="拖动调整导航顺序" className="lindo-sort-list" style={{ height: `calc(${order.length} * var(--sort-row))` }}
      onPointerMove={e => {
        if (drag && drag.pointer === e.pointerId) setDrag({ ...drag, offset: offsetAt(e, drag) });
      }}
      onPointerUp={e => {
        if (!drag || drag.pointer !== e.pointerId) return;
        const to = Math.round(drag.from + offsetAt(e, drag) / drag.height);
        if (to !== drag.from) onChange(moveNavItem(order, drag.from, to));
        setDrag(null);
      }}
      onPointerCancel={e => { if (drag?.pointer === e.pointerId) setDrag(null); }}
      onLostPointerCapture={e => { if (drag?.pointer === e.pointerId) setDrag(null); }}>
      {order.map((id, index) => {
        const Icon = navIcons[id];
        const held = drag?.from === index;
        const position = held ? slot : preview.indexOf(id);
        return <li key={id} data-nav-item={id} data-dragging={held}
          style={{ transform: `translateY(${position * 100}%)` }}>
          <button type="button" className="lindo-sort-row" aria-label={navLabels[id] + "，按上下方向键排序"}
            onPointerDown={e => {
              if (e.button !== 0 || e.isPrimary === false || drag) return;
              const height = e.currentTarget.parentElement!.getBoundingClientRect().height;
              if (!height) return;
              e.currentTarget.closest("ul")!.setPointerCapture(e.pointerId);
              setDrag({ from: index, pointer: e.pointerId, startY: e.clientY, height, offset: 0 });
            }}
            onKeyDown={e => {
              if (e.key === "Escape") { setDrag(null); return; }
              if (drag || (e.key !== "ArrowDown" && e.key !== "ArrowUp")) return;
              e.preventDefault();
              const to = index + (e.key === "ArrowDown" ? 1 : -1);
              if (to >= 0 && to < order.length) onChange(moveNavItem(order, index, to));
            }}>
            <Icon size={16} /><span>{navLabels[id]}</span><span aria-hidden="true" className="lindo-sort-grip" />
          </button>
        </li>;
      })}
    </ul>}
  </div>;
}
