import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { BODY_METRICS, MICROS } from './domain.js';
import { BOUND_KEYS } from './mcp.js';

const food = { name: 'Bebida de prueba', protein_g: 0.4, carbs_g: 6, fat_g: 0.1, kcal: 62 };

describe('nutrition tools over MCP', () => {
  let buildServer;
  let server;
  let client;
  const insert = vi.fn((data) => ({
    select: () => ({ single: async () => ({ data, error: null }) }),
  }));

  const target = { id: 'target', day: '2026-12-01', bounds: { kcal: { max: 2200 }, protein_g: { min: 120 } } };
  const updateTarget = vi.fn(() => ({ eq: async () => ({ error: null }) }));
  const from = vi.fn((table) => {
    if (table === 'foods') return { insert };
    if (table === 'targets') return { select: async () => ({ data: [target], error: null }), update: updateTarget };
    throw new Error(`Unexpected table: ${table}`);
  });

  beforeAll(async () => {
    vi.stubEnv('VITE_SUPABASE_URL', 'https://test.supabase.co');
    ({ buildServer } = await import('../../api/mcp.js'));
  });

  beforeEach(async () => {
    insert.mockClear();
    from.mockClear();
    updateTarget.mockClear();
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    server = buildServer({ from }, 'test-user');
    client = new Client({ name: 'nutri-test', version: '1.0.0' });
    await server.connect(serverTransport);
    await client.connect(clientTransport);
  });

  afterEach(async () => {
    await client.close();
    await server.close();
  });

  afterAll(() => vi.unstubAllEnvs());

  it.each(['create_food', 'update_food'])('publishes the MICROS keys and units in %s', async (name) => {
    const { tools } = await client.listTools();
    const { micros, kcal } = tools.find((tool) => tool.name === name).inputSchema.properties;
    expect(micros.additionalProperties).toBe(false);
    expect(Object.keys(micros.properties)).toEqual(MICROS.map(({ key }) => key));
    expect(micros.properties.alcohol_g.description).toContain('g por 100 g');
    expect(micros.properties.sodio_mg.description).toContain('mg por 100 g');
    expect(micros.properties.fibra_g.description).toContain('g por 100 g');
    expect(kcal.description).toMatch(/7·alcohol_g.*− 2·fibra_g.*− 1.6·polioles/);
  });

  it.each([
    ['create_food', food],
    ['update_food', { food_id: '00000000-0000-4000-8000-000000000001' }],
  ])('reports all valid micro keys before %s can write', async (name, input) => {
    const result = await client.callTool({ name, arguments: { ...input, micros: { sodium_mg: 1 } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain(`Claves de micro inválidas: sodium_mg. Válidas: ${MICROS.map(({ key }) => key).join(', ')}`);
    expect(from).not.toHaveBeenCalled();
  });

  it('publishes the body metric keys and their units', async () => {
    const { tools } = await client.listTools();
    const { metrics } = tools.find(({ name }) => name === 'log_measurement').inputSchema.properties;
    expect(metrics.additionalProperties).toBe(false);
    expect(Object.keys(metrics.properties)).toEqual(BODY_METRICS.map(({ key }) => key));
    expect(metrics.properties.peso_kg.description).toBe('Peso: kg');
    expect(metrics.properties.grasa_pct.description).toBe('Grasa corporal: %');
  });

  it('reports all valid body metric keys for an invalid key', async () => {
    const result = await client.callTool({ name: 'log_measurement', arguments: { metrics: { weight: 80 } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain(`Claves de medida inválidas: weight. Válidas: ${BODY_METRICS.map(({ key }) => key).join(', ')}`);
    expect(from).not.toHaveBeenCalled();
  });

  it('still rejects empty measurements', async () => {
    const result = await client.callTool({ name: 'log_measurement', arguments: { metrics: {} } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain('metrics debe ser un objeto no vacío');
    expect(from).not.toHaveBeenCalled();
  });

  it('publishes all bound keys', async () => {
    const { tools } = await client.listTools();
    const { bounds } = tools.find(({ name }) => name === 'set_target_bounds').inputSchema.properties;
    expect(bounds.additionalProperties).toBe(false);
    expect(Object.keys(bounds.properties)).toEqual([...BOUND_KEYS]);
    expect(Object.keys(bounds.properties)).toEqual(expect.arrayContaining(['kcal', 'protein_g', 'sodio_mg']));
  });

  it('reports all valid bound keys before reading or writing targets', async () => {
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { bounds: { sodium: { max: 2300 } } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain(`Claves de nutriente inválidas: sodium. Válidas: ${[...BOUND_KEYS].join(', ')}`);
    expect(from).not.toHaveBeenCalled();
  });

  it('removes a null bound and preserves the keys not sent', async () => {
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { day: target.day, bounds: { kcal: null } } });
    const expected = { protein_g: { min: 120 } };
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent).toMatchObject({ scope: 'override', bounds: expected });
    expect(result.structuredContent.bounds).toEqual(expected);
    expect(updateTarget).toHaveBeenCalledExactlyOnceWith({ bounds: expected });
  });

  it('shows rounded calories but estimates alcohol from the unrounded gap', async () => {
    const result = await client.callTool({ name: 'create_food', arguments: food });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.warnings).toHaveLength(1);
    const [warning] = result.structuredContent.warnings;
    expect(warning).toContain('62 kcal declaradas, 27 kcal calculadas');
    expect(warning).toContain('− 1.6·polioles');
    expect(warning).toContain('Si es bebida alcohólica, agrega micros.alcohol_g ≈ 5.1');
    expect(insert).toHaveBeenCalledWith(expect.objectContaining({ kcal: 62, micros: {} }));
  });

  it('returns no warning when the declared alcohol explains the energy', async () => {
    const result = await client.callTool({ name: 'create_food', arguments: { ...food, micros: { alcohol_g: 5.1 } } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.warnings).toEqual([]);
  });

  it.each([{ ...food, kcal: 0 }, { ...food, kcal: 90, micros: { alcohol_g: 1 } }])(
    'omits the alcohol hint on a negative gap or with alcohol already supplied',
    async (input) => {
      const result = await client.callTool({ name: 'create_food', arguments: input });
      expect(result.isError).not.toBe(true);
      expect(result.structuredContent.warnings).toHaveLength(1);
      expect(result.structuredContent.warnings[0]).not.toContain('Si es bebida alcohólica');
    }
  );
});
