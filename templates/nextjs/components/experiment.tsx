'use client';
import { applyVariant, chooseVariant, type Experiment, type Variant } from '@stuvvion/stuvgraph';
import { useEffect, useState } from 'react';
import type { Article } from '@/lib/stuvgraph';
import { CmsImage } from './cms-image';
import { RichText } from './rich-text';

/**
 * Cabecera y texto de una entrada. Si tiene una prueba A/B en marcha, el servidor envía el original y la variante se pone al
 * llegar al navegador; hasta entonces no se enseña, para que nadie vea cambiar el texto.
 */
export function ArticleBody({ values, experiment }: { values: Article; experiment?: Experiment }) {
    const [variant, setVariant] = useState<Variant | null>(null);
    useEffect(() => { if (experiment) setVariant(chooseVariant(experiment)); }, [experiment]);
    const shown = applyVariant(values, variant);
    return (
        <div data-waiting={experiment && !variant ? '' : undefined}>
            <h1>{shown.title}</h1>
            <CmsImage src={shown.image} alt="" priority />
            <RichText html={shown.content} />
        </div>
    );
}
