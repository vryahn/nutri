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
  const upsertMeasurement = vi.fn((data) => ({
    select: () => ({ single: async () => ({ data, error: null }) }),
  }));
  const from = vi.fn((table) => {
    if (table === 'foods') return { insert };
    if (table === 'targets') return { select: async () => ({ data: [target], error: null }), update: updateTarget };
    if (table === 'body_metrics') return {
      select: () => ({ eq: () => ({ maybeSingle: async () => ({ data: null, error: null }) }) }),
      upsert: upsertMeasurement,
    };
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
    upsertMeasurement.mockClear();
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

  it('reports the character counts of the published MCP catalog', async () => {
    const response = await client.listTools();
    const names = ['create_food', 'update_food', 'set_target_bounds', 'log_measurement'];
    const selected = names.map((name) => response.tools.find((tool) => tool.name === name));
    expect(selected.map((tool) => tool?.name)).toEqual(names);
    console.info('MCP_SCHEMA_CHARS', JSON.stringify({
      total: JSON.stringify(response).length,
      selectedTotal: JSON.stringify(selected).length,
      byTool: Object.fromEntries(selected.map((tool) => [tool.name, JSON.stringify(tool).length])),
    }));
  });

  it.each(['create_food', 'update_food'])('publishes the MICROS keys and units in %s', async (name) => {
    const { tools } = await client.listTools();
    const { micros, kcal } = tools.find((tool) => tool.name === name).inputSchema.properties;
    expect(micros.propertyNames.enum).toEqual(MICROS.map(({ key }) => key));
    expect(micros.propertyNames.enum).toEqual(expect.arrayContaining(['alcohol_g', 'sodio_mg', 'fibra_g']));
    expect(micros.additionalProperties).toEqual({ type: 'number' });
    expect(micros).not.toHaveProperty('properties');
    expect(micros.description).toContain('por 100 g');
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

  it('reports multiple invalid micro keys together', async () => {
    const result = await client.callTool({ name: 'create_food', arguments: { ...food, micros: { sodium_mg: 1, fiber_g: 2 } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain(`Claves de micro inválidas: sodium_mg, fiber_g. Válidas: ${MICROS.map(({ key }) => key).join(', ')}`);
    expect(from).not.toHaveBeenCalled();
  });

  it('publishes the body metric keys and the sleep threshold unit', async () => {
    const { tools } = await client.listTools();
    const { metrics } = tools.find(({ name }) => name === 'log_measurement').inputSchema.properties;
    expect(metrics.propertyNames.enum).toEqual(BODY_METRICS.map(({ key }) => key));
    expect(metrics.propertyNames.enum).toEqual(expect.arrayContaining(['peso_kg', 'grasa_pct']));
    expect(metrics.additionalProperties).toEqual({ type: 'number' });
    expect(metrics.description).toContain('sueno_corto: horas (umbral)');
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

  it('accepts a valid weight measurement', async () => {
    const metrics = { peso_kg: 80 };
    const result = await client.callTool({ name: 'log_measurement', arguments: { day: target.day, metrics } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.metrics).toEqual(metrics);
    expect(upsertMeasurement).toHaveBeenCalledExactlyOnceWith(
      { owner: 'test-user', day: target.day, metrics }, { onConflict: 'owner,day' },
    );
  });

  it('publishes all bound keys', async () => {
    const { tools } = await client.listTools();
    const { bounds } = tools.find(({ name }) => name === 'set_target_bounds').inputSchema.properties;
    expect(bounds.propertyNames.enum).toEqual([...BOUND_KEYS]);
    expect(bounds.propertyNames.enum).toEqual(expect.arrayContaining(['kcal', 'protein_g', 'sodio_mg']));
    expect(bounds).not.toHaveProperty('properties');
  });

  it('reports all valid bound keys before reading or writing targets', async () => {
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { bounds: { sodium: { min: 1500 } } } });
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

  it('accepts a calorie bound with both sides', async () => {
    const kcal = { min: 1800, max: 2200 };
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { day: target.day, bounds: { kcal } } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.bounds).toEqual({ kcal, protein_g: { min: 120 } });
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
