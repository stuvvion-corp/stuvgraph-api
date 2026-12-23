import type { ComponentType } from 'react';
import type { Block } from '@/lib/stuvgraph';
import { ProductGrid } from './product-grid';
import { RichText } from './rich-text';

/**
 * Un componente por cada grupo de campos del proyecto, con su identificador como clave (Studio › Field Groups). Para ver los campos
 * de cada uno: GET /v2/schema?format=typescript.
 */
const SECTIONS: Record<string, ComponentType<{ block: any }>> = {
    heroSection: ({ block }: { block: { headline?: string; body?: string } }) => (
        <section><h2>{block.headline}</h2><RichText html={block.body} /></section>
    ),
    // Un campo de tipo «product» llamado «products».
    productsSection: ({ block }: { block: { title?: string; products?: string[] } }) => <ProductGrid title={block.title} ids={block.products} />,
};

export function Sections({ blocks = [] }: { blocks?: Block[] }) {
    return blocks.map((block, i) => {
        const Section = SECTIONS[block.__component];
        if (Section) return <Section key={i} block={block} />;
        if (process.env.NODE_ENV === 'development') return <p key={i} className="notice">Falta el componente «{block.__component}» en components/sections.tsx.</p>;
        return null;
    });
}
