import { useState } from 'react';
const placeholder =
  'data:image/svg+xml,' +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48"><rect width="48" height="48" rx="5" fill="#edf2f7"/><path d="M6 38L19 20L26 28L32 23L42 38Z" fill="#94a3b8"/><circle cx="32" cy="13" r="4" fill="#94a3b8"/></svg>',
  );

export function ProductImage({ url, alt }: { url?: string | null; alt: string }) {
  const [failed, setFailed] = useState(false);
  const src = failed ? null : url;
  return (
    <img
      width={48}
      height={48}
      style={{ objectFit: 'cover' }}
      alt={alt}
      referrerPolicy="no-referrer"
      src={src || placeholder}
      onError={src ? () => setFailed(true) : undefined}
    />
  );
}
