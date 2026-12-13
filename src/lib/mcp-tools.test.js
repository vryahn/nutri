import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { MICROS } from './domain.js';

const food = { name: 'Bebida de prueba', protein_g: 0.4, carbs_g: 6, fat_g: 0.1, kcal: 62 };

describe('food tools over MCP', () => {
  let buildServer;
  let server;
  let client;
  const insert = vi.fn((data) => ({
    select: () => ({ single: async () => ({ data, error: null }) }),
  }));

  beforeAll(async () => {
    vi.stubEnv('VITE_SUPABASE_URL', 'https://test.supabase.co');
    ({ buildServer } = await import('../../api/mcp.js'));
  });

  beforeEach(async () => {
    insert.mockClear();
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    server = buildServer({ from: () => ({ insert }) }, 'test-user');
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

  it('rejects an unknown micro key before writing', async () => {
    const result = await client.callTool({ name: 'create_food', arguments: { ...food, micros: { sodium_mg: 1 } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toMatch(/sodium_mg/);
    expect(insert).not.toHaveBeenCalled();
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
