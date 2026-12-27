import React from "react";

interface BrandLogoProps {
  size?: "sm" | "md";
}

export function BrandLogo({ size = "md" }: BrandLogoProps) {
  const iconSize = size === "sm" ? 28 : 34;
  const fontSize = size === "sm" ? 17 : 20;

  return (
    <span
      style={{
        display: "inline-flex",
        alignItems: "center",
        gap: 10,
        userSelect: "none",
      }}
    >
      <svg
        width={iconSize}
        height={iconSize}
        viewBox="0 0 36 36"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
        aria-hidden="true"
      >
        {/* Couverture supérieure bleue (livre / toque stylisée) */}
        <path
          d="M18 4L32.5 11.4L18 18.8L3.5 11.4L18 4Z"
          fill="#2657DB"
        />
        {/* Page gauche bleu marine */}
        <path
          d="M6.5 15.2L17 20.5V31.2L6.5 25.8V15.2Z"
          fill="#122341"
        />
        {/* Page droite verte */}
        <path
          d="M29.5 15.2L19 20.5V31.2L29.5 25.8V15.2Z"
          fill="#05644E"
        />
        {/* Reflet clair sur la reliure */}
        <path
          d="M18 18.8L29.5 13V15.2L18 21L6.5 15.2V13L18 18.8Z"
          fill="#5B86F5"
        />
      </svg>
      <span
        style={{
          fontFamily: "var(--sc-font-heading)",
          fontWeight: 800,
          fontSize,
          letterSpacing: "-0.025em",
          color: "var(--sc-ink)",
          lineHeight: 1,
        }}
      >
        SmartCampus
      </span>
    </span>
  );
}
