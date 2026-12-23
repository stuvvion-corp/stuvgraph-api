const encoder = new TextEncoder();
const hex = (value: string) => Uint8Array.from(value.match(/../g) ?? [], (pair) => parseInt(pair, 16));

/**
 * Comprueba que un webhook viene de StuvGraph y no es una repetición. `body` es el cuerpo tal como llegó, sin interpretar;
 * `signature`, la cabecera `X-Stuvgraph-Signature`.
 */
export async function verifyWebhook(body: string, signature: string | null | undefined, secret: string, toleranceSeconds = 300): Promise<boolean> {
    const match = /^t=(\d+),v1=([0-9a-f]{64})$/.exec(signature ?? '');
    if (!match) return false;
    const [, timestamp = '', digest = ''] = match;
    if (Math.abs(Date.now() / 1000 - Number(timestamp)) > toleranceSeconds) return false;
    const key = await crypto.subtle.importKey('raw', encoder.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['verify']);
    return crypto.subtle.verify('HMAC', key, hex(digest), encoder.encode(`${timestamp}.${body}`));
}
