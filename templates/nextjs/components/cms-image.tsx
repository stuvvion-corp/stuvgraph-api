import { imageSrcSet, imageUrl, type ImageRatio } from '@stuvvion/stuvgraph';

/** Imagen de la biblioteca en el tamaño que necesita cada pantalla. */
export function CmsImage({ src, alt, ratio = '16:9', sizes = '(min-width: 768px) 720px, 100vw', priority = false }: {
    src?: string; alt: string; ratio?: ImageRatio; sizes?: string; priority?: boolean;
}) {
    if (!src) return null;
    return (
        <img src={imageUrl(src, { width: 828, ratio })} srcSet={imageSrcSet(src, { ratio })} sizes={sizes} alt={alt}
            style={{ aspectRatio: ratio.replace(':', ' / ') }} loading={priority ? 'eager' : 'lazy'} fetchPriority={priority ? 'high' : undefined} />
    );
}
