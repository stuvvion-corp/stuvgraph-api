export type ImageRatio = '1:1' | '4:3' | '3:2' | '16:9' | '1.91:1' | '3:4' | '2:3' | '9:16';
export type ImageOptions = {
    /** Se ajusta al siguiente ancho disponible y nunca se amplía. */
    width?: number;
    /** Recorta en la zona con más contenido. */
    ratio?: ImageRatio;
    /** Por defecto `auto`: WebP si el navegador lo acepta. */
    format?: 'auto' | 'webp' | 'jpg' | 'png';
    quality?: 50 | 65 | 75 | 85;
};

const WIDTHS = [384, 640, 828, 1080, 1200, 1920];

/** Dirección de una imagen de la biblioteca a la medida pedida. Las que no son de StuvGraph se devuelven igual. */
export function imageUrl(src: string, options: ImageOptions = {}): string {
    if (!src.includes('/public/media/')) return src;
    const [address = '', query] = src.split('?', 2);
    const params = new URLSearchParams(query);
    if (options.width) params.set('w', String(Math.round(options.width)));
    if (options.ratio) params.set('ar', options.ratio);
    params.set('fm', options.format ?? 'auto');
    if (options.quality) params.set('q', String(options.quality));
    return `${address}?${params}`;
}

/** Valor de `srcset` para que el navegador elija el ancho. Úsalo con `sizes`. */
export function imageSrcSet(src: string, options: Omit<ImageOptions, 'width'> & { widths?: number[] } = {}): string | undefined {
    if (!src.includes('/public/media/')) return undefined;
    const { widths = WIDTHS, ...rest } = options;
    return widths.map((width) => `${imageUrl(src, { ...rest, width })} ${width}w`).join(', ');
}
