/**
 * Pruebas A/B en el navegador. El script de observabilidad es quien cuenta las visitas; si todavía no ha cargado, la elección se
 * hace aquí con el mismo formato y lo demás espera en su cola, así que el orden de carga no importa.
 */
export type Goal = { type: 'PATH' | 'EVENT'; value: string };
export type Variant = { key: string; weight: number; values: Record<string, unknown> };
export type Experiment = { id: string; goal: Goal; variants: Variant[] };

type Call = ['exposure', Experiment, string] | ['conversion', string];
type Script = { variant?: (experiment: Experiment) => Variant; q?: { push(call: Call): unknown } };

const storageKey = (id: string) => `stuvgraph:ab:${id}`;

function script(): Script {
    const scope = window as unknown as { stuvgraph?: Script };
    scope.stuvgraph ??= { q: [] as Call[] };
    return scope.stuvgraph;
}

function draw(variants: Variant[]): Variant {
    let at = Math.random() * variants.reduce((sum, v) => sum + v.weight, 0);
    for (const variant of variants) {
        at -= variant.weight;
        if (at < 0) return variant;
    }
    return variants[0]!;
}

/** Variante de este visitante, siempre la misma, y la cuenta como vista. Llámala solo en el navegador. */
export function chooseVariant(experiment: Experiment): Variant {
    const loaded = script();
    if (loaded.variant) return loaded.variant(experiment);
    let known: string | undefined;
    try {
        known = JSON.parse(localStorage.getItem(storageKey(experiment.id)) ?? 'null')?.variant;
    } catch { /* sin almacenamiento, se elige de nuevo */ }
    const chosen = experiment.variants.find((v) => v.key === known) ?? draw(experiment.variants);
    if (chosen.key !== known) {
        try {
            localStorage.setItem(storageKey(experiment.id), JSON.stringify({ variant: chosen.key, goal: experiment.goal, seen: false }));
        } catch { /* sin almacenamiento */ }
    }
    loaded.q?.push(['exposure', experiment, chosen.key]);
    return chosen;
}

/** Valores de la entrada con los cambios de la variante. */
export function applyVariant<Values extends object>(values: Values, variant: Variant | null | undefined): Values {
    return variant ? { ...values, ...variant.values } : values;
}

/** Cuenta un objetivo de tipo evento. Los de tipo página se cuentan solos. */
export function trackConversion(event: string): void {
    script().q?.push(['conversion', event]);
}
