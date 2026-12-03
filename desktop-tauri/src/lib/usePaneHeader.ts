import { useCallback, useRef, useState } from "react";

// Filters and category drawers can change the height of a pinned toolbar.
export function usePaneHeader() {
  const [height, setHeight] = useState(0);
  const heightRef = useRef(0);
  const ref = useCallback((header: HTMLDivElement | null) => {
    if (!header) return;
    const measure = () => {
      heightRef.current = header.offsetHeight;
      setHeight(heightRef.current);
    };
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(measure);
    observer.observe(header);
    return () => observer.disconnect();
  }, []);
  return { ref, height, heightRef };
}
