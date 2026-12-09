import greeting from "../assets/lindo_mascot_greeting.png?url";
import rest from "../assets/lindo_mascot_rest.png?url";
import retry from "../assets/lindo_mascot_retry.png?url";
import success from "../assets/lindo_mascot_success.png?url";
import waiting from "../assets/lindo_mascot_waiting.png?url";

const illustrations = { greeting, rest, retry, success, waiting };

export function MascotIllustration({
  pose, sizePx, alt = "", className = "",
}: {
  pose: keyof typeof illustrations;
  sizePx: number;
  alt?: string;
  className?: string;
}) {
  return (
    <img
      src={illustrations[pose]}
      width={sizePx}
      height={sizePx}
      alt={alt}
      draggable={false}
      className={`inline-block shrink-0 select-none object-contain pointer-events-none ${className}`}
    />
  );
}
