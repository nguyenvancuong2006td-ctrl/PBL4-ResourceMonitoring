interface TuxMascotProps {
  className?: string;
}

export default function TuxMascot({ className }: TuxMascotProps) {
  return (
    <svg
      viewBox="0 0 160 160"
      className={className}
      role="img"
      aria-label="Tux Linux - PBL4 System Monitor"
      xmlns="http://www.w3.org/2000/svg"
    >
      <defs>
        <linearGradient id="tuxBody" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stopColor="#334155" />
          <stop offset="55%" stopColor="#111827" />
          <stop offset="100%" stopColor="#020617" />
        </linearGradient>

        <linearGradient id="tuxBlue" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stopColor="#67e8f9" />
          <stop offset="100%" stopColor="#0284c7" />
        </linearGradient>

        <linearGradient id="tuxBelly" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stopColor="#ffffff" />
          <stop offset="100%" stopColor="#dbeafe" />
        </linearGradient>

        <filter id="tuxShadow" x="-30%" y="-30%" width="160%" height="160%">
          <feGaussianBlur stdDeviation="3" />
        </filter>
      </defs>

      {/* Nền icon */}
      <circle cx="80" cy="80" r="73" fill="#0f172a" />
      <circle
        cx="80"
        cy="80"
        r="70"
        fill="none"
        stroke="#164e63"
        strokeWidth="1.5"
      />

      {/* Vầng sáng phía sau */}
      <circle
        cx="80"
        cy="82"
        r="53"
        fill="#06b6d4"
        opacity="0.08"
      />

      {/* Bóng */}
      <ellipse
        cx="80"
        cy="143"
        rx="36"
        ry="6"
        fill="#000000"
        opacity="0.3"
        filter="url(#tuxShadow)"
      />

      {/* Hai chân */}
      <path
        d="M58 127 Q48 132 43 141 Q55 146 73 141 L78 133Z"
        fill="#f59e0b"
      />
      <path
        d="M82 133 L88 141 Q105 147 117 141 Q112 132 101 127Z"
        fill="#f59e0b"
      />

      {/* Thân chim cánh cụt */}
      <ellipse
        cx="80"
        cy="87"
        rx="49"
        ry="55"
        fill="url(#tuxBody)"
        stroke="#475569"
        strokeWidth="1.5"
      />

      {/* Cánh trái */}
      <path
        d="M39 76 Q16 82 25 111 Q31 125 48 119 L59 97Z"
        fill="#1e293b"
        stroke="#475569"
        strokeWidth="1.5"
      />

      {/* Cánh phải */}
      <path
        d="M121 76 Q144 82 135 111 Q129 125 112 119 L101 97Z"
        fill="#1e293b"
        stroke="#475569"
        strokeWidth="1.5"
      />

      {/* Bụng trắng */}
      <ellipse
        cx="80"
        cy="97"
        rx="34"
        ry="39"
        fill="url(#tuxBelly)"
      />

      {/* Đầu */}
      <circle
        cx="80"
        cy="48"
        r="38"
        fill="url(#tuxBody)"
        stroke="#475569"
        strokeWidth="1.5"
      />

      {/* Mặt trắng */}
      <ellipse cx="80" cy="57" rx="28" ry="24" fill="#f8fafc" />

      {/* Mắt trái */}
      <ellipse cx="67" cy="52" rx="5" ry="7" fill="#0f172a" />
      <circle cx="65" cy="49" r="2" fill="#ffffff" />

      {/* Mắt phải */}
      <ellipse cx="93" cy="52" rx="5" ry="7" fill="#0f172a" />
      <circle cx="91" cy="49" r="2" fill="#ffffff" />

      {/* Má hồng */}
      <ellipse cx="55" cy="65" rx="6" ry="3.5" fill="#fda4af" opacity="0.8" />
      <ellipse cx="105" cy="65" rx="6" ry="3.5" fill="#fda4af" opacity="0.8" />

      {/* Mỏ */}
      <path
        d="M70 64 Q80 57 90 64 L80 75Z"
        fill="#fbbf24"
        stroke="#d97706"
        strokeWidth="1"
      />

      {/* Tai nghe */}
      <path
        d="M43 53 C37 15 123 15 117 53"
        fill="none"
        stroke="#0891b2"
        strokeWidth="6"
        strokeLinecap="round"
      />

      {/* Đệm tai trái */}
      <rect
        x="35"
        y="45"
        width="13"
        height="25"
        rx="6"
        fill="url(#tuxBlue)"
        stroke="#a5f3fc"
        strokeWidth="1.5"
      />

      {/* Đệm tai phải */}
      <rect
        x="112"
        y="45"
        width="13"
        height="25"
        rx="6"
        fill="url(#tuxBlue)"
        stroke="#a5f3fc"
        strokeWidth="1.5"
      />

      {/* Micro */}
      <path
        d="M118 68 Q125 82 110 84"
        fill="none"
        stroke="#38bdf8"
        strokeWidth="2.5"
        strokeLinecap="round"
      />
      <circle cx="108" cy="84" r="3" fill="#67e8f9" />

      {/* Màn hình giám sát trên bụng */}
      <rect
        x="56"
        y="87"
        width="48"
        height="32"
        rx="6"
        fill="#0f172a"
        stroke="#38bdf8"
        strokeWidth="2"
      />

      {/* Màn hình bên trong */}
      <rect
        x="60"
        y="91"
        width="40"
        height="24"
        rx="3"
        fill="#082f49"
      />

      {/* Đường biểu đồ CPU */}
      <path
        d="M63 106 L69 106 L73 98 L78 109 L83 101 L88 104 L93 96 L97 96"
        fill="none"
        stroke="#22d3ee"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
      />

      {/* Đèn trạng thái */}
      <circle cx="65" cy="94" r="1.5" fill="#4ade80" />
      <circle cx="70" cy="94" r="1.5" fill="#facc15" />

      {/* Tín hiệu mạng */}
      <g
        fill="none"
        stroke="#22d3ee"
        strokeWidth="2"
        strokeLinecap="round"
      >
        <path d="M18 37 Q27 27 36 37" opacity="0.7" />
        <path d="M14 30 Q27 17 40 30" opacity="0.5" />
        <path d="M124 37 Q133 27 142 37" opacity="0.7" />
        <path d="M120 30 Q133 17 146 30" opacity="0.5" />
      </g>

      {/* Các đèn trạng thái xung quanh */}
      <circle cx="20" cy="85" r="3" fill="#4ade80" />
      <circle cx="140" cy="85" r="3" fill="#4ade80" />
      <circle cx="43" cy="130" r="2" fill="#22d3ee" />
      <circle cx="117" cy="130" r="2" fill="#22d3ee" />

      {/* Viền sáng dưới icon */}
      <path
        d="M54 151 Q80 157 106 151"
        fill="none"
        stroke="#06b6d4"
        strokeWidth="2"
        strokeLinecap="round"
        opacity="0.7"
      />
    </svg>
  );
}