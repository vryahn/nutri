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
  const rpc = vi.fn();
  const from = vi.fn((table) => {
    if (table === 'foods') return { insert };
    throw new Error(`Unexpected table: ${table}`);
  });

  const sectionNames = ['Desayuno', 'Pre-entreno', 'Colación'];
  function mealLabels() {
    const order = vi.fn(async () => ({ data: sectionNames.map((name, id) => ({ id, name })) }));
    const is = vi.fn(() => ({ order }));
    const select = vi.fn(() => ({ is }));
    return { select, is, order };
  }

  beforeAll(async () => {
    vi.stubEnv('VITE_SUPABASE_URL', 'https://test.supabase.co');
    ({ buildServer } = await import('../../api/mcp.js'));
  });

  beforeEach(async () => {
    insert.mockClear();
    from.mockClear();
    rpc.mockReset();
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    server = buildServer({ from, rpc }, 'test-user');
    client = new Client({ name: 'nutri-test', version: '1.0.0' });
    await server.connect(serverTransport);
    await client.connect(clientTransport);
  });

  afterEach(async () => {
    await client.close();
    await server.close();
  });

  afterAll(() => vi.unstubAllEnvs());

  it('chooses the local date at midnight and respects an explicit day', async () => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date('2026-12-15T05:30:00Z'));
    try {
      await from.withImplementation(() => ({ select: async () => ({ data: [] }) }), async () => {
        for (const [input, date] of [
          [{}, '2026-12-14'],
          [{ time_zone: 'America/Cancun' }, '2026-12-15'],
          [{ time_zone: 'America/Cancun', day: '2026-12-11' }, '2026-12-11'],
        ]) {
          const result = await client.callTool({ name: 'get_targets', arguments: input });
          expect(result.structuredContent.day).toBe(date);
        }
      });
    } finally { vi.useRealTimers(); }
  });

  it('returns an expired reference only during the gap without a usable date override', async () => {
    const end = '2026-12-31';
    const following = '2027-01-01';
    const phase = { valid_from: '2026-12-12', kcal: 2078, rules: { valid_until: end } };
    const rows = [{ ...phase, dow: 4 }, { ...phase, dow: 5 }];
    const successor = { valid_from: following, dow: 5, kcal: 2300 };
    const override = { day: following, kcal: 2350 };
    const query = async (data, day) => {
      let result;
      await from.withImplementation(() => ({ select: async () => ({ data }) }), async () => {
        result = await client.callTool({ name: 'get_targets', arguments: { day } });
      });
      return result.structuredContent;
    };
    expect(await query(rows, end)).toEqual({ day: end, resolved: rows[0] });
    expect(await query(rows, following)).toMatchObject({ day: following, resolved: null, expired_until: end });
    expect(await query([...rows, successor], following)).toEqual({ day: following, resolved: successor });
    expect(await query([...rows, override], following)).toEqual({ day: following, resolved: override });
    const noLimit = { ...rows[1], rules: {} };
    expect(await query([noLimit], following)).toEqual({ day: following, resolved: noLimit });
  });

  it('passes a named local time zone to atomic writes and rejects unknown zones', async () => {
    rpc.mockResolvedValue({ data: { day: target.day, metrics: { peso_kg: 70 } } });
    const input = { metrics: { peso_kg: 70 }, time_zone: 'America/Cancun' };
    await client.callTool({ name: 'log_measurement', arguments: input });
    expect(rpc.mock.calls[0][1].p_payload).toEqual(input);
    const invalid = await client.callTool({ name: 'log_measurement', arguments: { ...input, time_zone: 'Invalid/Nowhere' } });
    expect(invalid.isError).toBe(true);
    expect(rpc).toHaveBeenCalledTimes(1);
  });

  it('separates plain water from the observed total in get_day across entry pages', async () => {
    const day = target.day;
    const recipe = { day, recipe_id: 'soup', grams: 175, kcal: 0, micros: { agua_ml: 175 } };
    const preferred = { day, food_id: 'preferred', grams: 250, kcal: 0, micros: { agua_ml: 250, sodio_mg: 5 } };
    const legacy = { day, food_id: 'legacy', grams: 350.25, kcal: 0, micros: { agua_ml: 350.25 } };
    const rows = [...Array.from({ length: 998 }, () => ({ day, food_id: 'dry', micros: {} })), recipe, preferred, legacy];
    const portion = { day, grams: 50, food_id: 'cereal', meal_label_id: 'lunch', kcal: 75 };
    rows[0] = { ...portion, id: 'a', created_at: day + 'T12:00:00Z' };
    rows.push({ ...portion, id: 'b', created_at: day + 'T12:22:00Z' });
    const totals = { day, micros: { agua_ml: 775.25, sodio_mg: 100, potasio_mg: 0 }, micros_complete: { potasio_mg: true } };
    const range = vi.fn(async (start, end) => ({ data: rows.slice(start, end + 1) }));
    const query = { order: () => query, range };
    await from.withImplementation((table) => {
      if (table === 'meal_labels') return mealLabels();
      if (table === 'entry_nutrients') return { select: () => ({ eq: () => query }) };
      if (table === 'prefs') return { select: () => ({ maybeSingle: async () => ({ data: { water_food_id: 'preferred' } }) }) };
      if (table === 'daily_totals') return { select: () => ({ eq: () => ({ maybeSingle: async () => ({ data: totals }) }) }) };
      throw new Error(`Unexpected table: ${table}`);
    }, async () => {
      const result = await client.callTool({ name: 'get_day', arguments: { day } });
      expect(result.isError).not.toBe(true);
      expect(result.structuredContent.micro_coverage).toMatchObject({
        sodio_mg: 'partial', potasio_mg: 'complete', magnesio_mg: 'unknown',
      });
      expect(result.structuredContent).toMatchObject({ day, logged: true, totals, labels: sectionNames, possible_duplicate_ids: ['a', 'b'], water: { plain_ml: 600.25, total_ml: 775.25, total_coverage: 'partial' } });
    });
    expect(range.mock.calls).toEqual([[0, 999], [1000, 1999]]);
  });

  it('lists active sections in get_day even when the day is empty', async () => {
    const day = target.day;
    const labels = mealLabels();
    const maybeSingle = async () => ({ data: null });
    const query = { order: () => query, range: async () => ({ data: [] }) };
    await from.withImplementation((table) => {
      if (table === 'meal_labels') return labels;
      if (table === 'entry_nutrients') return { select: () => ({ eq: () => query }) };
      if (table === 'prefs') return { select: () => ({ maybeSingle }) };
      if (table === 'daily_totals') return { select: () => ({ eq: () => ({ maybeSingle }) }) };
      throw new Error(`Unexpected table: ${table}`);
    }, async () => {
      const result = await client.callTool({ name: 'get_day', arguments: { day } });
      expect(result.isError).not.toBe(true);
      expect(result.structuredContent).toMatchObject({ day, logged: false, labels: sectionNames });
    });
    expect(labels.select).toHaveBeenCalledWith('name');
    expect(labels.is).toHaveBeenCalledWith('archived_at', null);
    expect(labels.order).toHaveBeenCalledWith('sort_order');
  });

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
    rpc.mockResolvedValueOnce({ data: { day: target.day, metrics } });
    const result = await client.callTool({ name: 'log_measurement', arguments: { day: target.day, metrics } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.metrics).toEqual(metrics);
    expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
      p_tool: 'log_measurement', p_payload: { day: target.day, metrics },
    });
    expect(from).not.toHaveBeenCalled();
  });

  it('passes the confirmed measurement keys to the RPC and surfaces a conflict', async () => {
    const operation_id = '00000000-0000-4000-8000-000000000004';
    const payload = { day: target.day, metrics: { peso_kg: 81 }, expected_metrics: { peso_kg: 80 } };
    rpc.mockResolvedValueOnce({ error: { message: 'La medición cambió.' } });
    const result = await client.callTool({ name: 'log_measurement', arguments: { ...payload, operation_id } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain('La medición cambió.');
    expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
      p_tool: 'log_measurement', p_payload: payload, p_id: operation_id,
    });
  });

  it('publishes all bound keys and the operational sodium floor', async () => {
    const { tools } = await client.listTools();
    const tool = tools.find(({ name }) => name === 'set_target_bounds');
    const { bounds } = tool.inputSchema.properties;
    expect(tool.description).toContain('El piso operativo de sodio en Nutri es de 1,500 mg.');
    expect(bounds.propertyNames.enum).toEqual([...BOUND_KEYS]);
    expect(bounds.propertyNames.enum).toEqual(expect.arrayContaining(['kcal', 'protein_g', 'sodio_mg']));
    expect(bounds).not.toHaveProperty('properties');
  });

  it('distinguishes recorded measurements from derived FFMI', async () => {
    const { tools } = await client.listTools();
    const { description } = tools.find(({ name }) => name === 'get_measurements');
    expect(description).toContain('FFMI sin normalizar con el peso y la grasa de Medidas y la altura del Perfil');
    expect(description).toContain('Anthropometry registra el FFMI normalizado de la BIA');
  });

  it('reports all valid bound keys before reading or writing targets', async () => {
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { bounds: { sodium: { min: 1500 } } } });
    expect(result.isError).toBe(true);
    expect(result.content[0].text).toContain(`Claves de nutriente inválidas: sodium. Válidas: ${[...BOUND_KEYS].join(', ')}`);
    expect(from).not.toHaveBeenCalled();
  });

  it('sends an explicit removal and leaves unmentioned bounds in the database', async () => {
    const bounds = { kcal: null };
    const expected = { protein_g: { min: 120 } };
    rpc.mockResolvedValueOnce({ data: { day: target.day, scope: 'override', bounds: expected } });
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { day: target.day, bounds } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent).toMatchObject({ scope: 'override', bounds: expected });
    expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
      p_tool: 'set_target_bounds', p_payload: { day: target.day, bounds },
    });
    expect(from).not.toHaveBeenCalled();
  });

  it('accepts a calorie bound with both sides', async () => {
    const kcal = { min: 1800, max: 2200 };
    const bounds = { ...target.bounds, kcal };
    rpc.mockResolvedValueOnce({ data: { day: target.day, scope: 'override', bounds } });
    const result = await client.callTool({ name: 'set_target_bounds', arguments: { day: target.day, bounds: { kcal } } });
    expect(result.isError).not.toBe(true);
    expect(result.structuredContent.bounds).toEqual({ kcal, protein_g: { min: 120 } });
  });

  it('retries a recipe through the same atomic RPC without a separate ingredient write', async () => {
    const operation_id = '00000000-0000-4000-8000-000000000001';
    const food_id = '00000000-0000-4000-8000-000000000002';
    const id = '00000000-0000-4000-8000-000000000003';
    const args = { name: 'QA', cooked_weight_g: 100, items: [{ food_id, grams: 50 }, { food_id, grams: 20 }], operation_id };
    const saved = { id, name: 'QA', kcal: 70, protein_g: 0, carbs_g: 17.5, fat_g: 0, micros: {}, micros_complete: {} };
    rpc.mockResolvedValueOnce({ error: { message: 'Sin respuesta' } }).mockResolvedValue({ data: saved });
    expect((await client.callTool({ name: 'create_recipe', arguments: args })).isError).toBe(true);
    const result = await client.callTool({ name: 'create_recipe', arguments: args });
    expect(result.structuredContent).toEqual({ ...saved, warnings: [] });
    expect(rpc).toHaveBeenCalledTimes(2);
    expect(rpc.mock.calls[0]).toEqual(rpc.mock.calls[1]);
    expect(rpc).toHaveBeenCalledWith('mcp_write', {
      p_tool: 'create_recipe', p_id: operation_id,
      p_payload: { name: 'QA', cooked_weight_g: 100, items: [{ food_id, grams: 70 }], portions: [] },
    });
    expect(from).not.toHaveBeenCalled();
  });

  it('preserves the caller operation ID and leaves an omitted diary day absent on retries', async () => {
    const operation_id = '00000000-0000-4000-8000-000000000001';
    const food_id = '00000000-0000-4000-8000-000000000002';
    const entry = { food_id, grams: 150 };
    rpc.mockResolvedValue({ data: [{ ...entry, id: 'entry' }] });
    for (let retry = 0; retry < 2; retry++) {
      const result = await client.callTool({ name: 'log_entry', arguments: { ...entry, operation_id } });
      expect(result.structuredContent.entries).toEqual([{ ...entry, id: 'entry' }]);
    }
    expect(from).not.toHaveBeenCalled();
    expect(rpc.mock.calls).toEqual(Array.from({ length: 2 }, () => ['mcp_write', {
      p_tool: 'log_entry', p_id: operation_id, p_payload: entry,
    }]));
  });

  it('resolves the active section before sending a labeled entry to mcp_write', async () => {
    const labels = mealLabels();
    const operation_id = '00000000-0000-4000-8000-000000000001';
    rpc.mockResolvedValue({ data: [] });
    const eq = vi.fn(() => ({ maybeSingle: async () => ({ data: null }) }));
    await from.withImplementation(table => table === 'mcp_entry_labels' ? { select: () => ({ eq }) } : labels, async () => {
      const entry = { item: 'QA', grams: 100, operation_id };
      for (const label of ['Preentreno', 'Pre-entreno']) {
        const result = await client.callTool({ name: 'log_entry', arguments: { ...entry, label } });
        expect(result.isError).not.toBe(true);
      }
    });
    expect(eq).toHaveBeenCalledWith('id', operation_id);
    expect(from).toHaveBeenCalledWith('meal_labels');
    expect(labels.is).toHaveBeenCalledWith('archived_at', null);
    expect(rpc).toHaveBeenCalledTimes(2);
    expect(rpc.mock.calls[0]).toEqual(rpc.mock.calls[1]);
    expect(rpc).toHaveBeenCalledWith('mcp_write', {
      p_tool: 'log_entry', p_id: operation_id, p_payload: { item: 'QA', grams: 100, label: 'Pre-entreno' },
    });
  });

  it('replays a labeled entry after archival without resolving a new active name', async () => {
    const operation_id = '00000000-0000-4000-8000-000000000001';
    const entry = { item: 'QA', grams: 100, label: 'Preentreno', operation_id };
    rpc.mockResolvedValue({ data: [{ id: 'original' }] });
    const maybeSingle = async () => ({ data: { name: 'Pre-Entreno' } });
    await from.withImplementation(() => ({ select: () => ({ eq: () => ({ maybeSingle }) }) }), async () => {
      const result = await client.callTool({ name: 'log_entry', arguments: entry });
      expect(result.structuredContent.entries).toEqual([{ id: 'original' }]);
      const changed = await client.callTool({ name: 'log_entry', arguments: { ...entry, label: 'Cena' } });
      expect(changed.isError).toBe(true);
    });
    expect(from).not.toHaveBeenCalledWith('meal_labels');
    expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
      p_tool: 'log_entry', p_id: operation_id, p_payload: { item: 'QA', grams: 100, label: 'Pre-Entreno' },
    });
  });

  it('never guesses between case variants when logging a recipe', async () => {
    const labels = mealLabels();
    labels.order.mockResolvedValue({ data: [{ name: 'Pre-entreno' }, { name: 'Pre-Entreno' }] });
    await from.withImplementation(() => labels, async () => {
      const entry = { recipe_id: '00000000-0000-4000-8000-000000000002', grams: 100 };
      const result = await client.callTool({ name: 'log_entry', arguments: { ...entry, label: 'Preentreno' } });
      expect(result.isError).toBe(true);
      expect(result.content[0].text).toContain('ambigua');
      expect(rpc).not.toHaveBeenCalled();
      rpc.mockResolvedValue({ data: [] });
      await client.callTool({ name: 'log_entry', arguments: { ...entry, label: 'Pre-Entreno' } });
      expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
        p_tool: 'log_entry', p_payload: { ...entry, label: 'Pre-Entreno' },
      });
    });
  });

  it('fails closed without exposing database details if labels cannot be read', async () => {
    const labels = mealLabels();
    labels.order.mockResolvedValueOnce({ error: { message: 'INTERNAL_DETAIL' } });
    await from.withImplementation(() => labels, async () => {
      const result = await client.callTool({ name: 'log_entry', arguments: { item: 'QA', grams: 100, label: 'Cena' } });
      expect(result.isError).toBe(true);
      expect(result.content[0].text).toContain('No se pudieron consultar las secciones');
      expect(result.content[0].text).not.toContain('INTERNAL_DETAIL');
    });
    expect(rpc).not.toHaveBeenCalled();
  });

  it('rejects an unknown section without a write', async () => {
    await from.withImplementation(mealLabels, async () => {
      const result = await client.callTool({ name: 'log_entry', arguments: { item: 'QA', grams: 100, label: 'Merienda' } });
      expect(result.isError).toBe(true);
      expect(result.content[0].text).toContain('Sección "Merienda" no existe. Usa una de: Desayuno, Pre-entreno, Colación.');
    });
    expect(rpc).not.toHaveBeenCalled();
  });

  it.each([null, '', '  '])('logs %j as no section without reading labels', async (label) => {
    rpc.mockResolvedValue({ data: [] });
    const result = await client.callTool({ name: 'log_entry', arguments: { item: 'QA', grams: 100, label } });
    expect(result.isError).not.toBe(true);
    expect(from).not.toHaveBeenCalled();
    expect(rpc).toHaveBeenCalledWith('mcp_write', {
      p_tool: 'log_entry', p_payload: { item: 'QA', grams: 100, label: null },
    });
  });

  it('publishes the explicit creation tool with both inputs required', async () => {
    const { tools } = await client.listTools();
    const tool = tools.find(({ name }) => name === 'create_meal_label');
    expect(tool.inputSchema.required).toEqual(['name', 'user_request']);
    expect(tool.description).toContain('Nunca la uses para resolver un error de log_entry.');
  });

  it.each([
    { name: 'Merienda' },
    { user_request: 'Crea la sección Merienda.' },
    { name: '  ', user_request: 'Crea la sección Merienda.' },
    { name: 'Merienda', user_request: '  ' },
    { name: 'Merienda', user_request: 'No crees la sección Merienda.' },
    { name: 'Merienda', user_request: 'Crea la sección Cena.' },
    { name: 'Merienda', user_request: 'Registra una manzana en Merienda.' },
  ])('rejects creation before reading sections for %j', async (input) => {
    const result = await client.callTool({ name: 'create_meal_label', arguments: input });
    expect(result.isError).toBe(true);
    expect(from).not.toHaveBeenCalled();
    expect(rpc).not.toHaveBeenCalled();
  });

  it.each(['Pre-entreno', 'preentreno'])('rejects active section equivalent %j without writing', async (name) => {
    const user_request = `Crea la sección “${name}”.`;
    const labels = mealLabels();
    await from.withImplementation(() => labels, async () => {
      const result = await client.callTool({ name: 'create_meal_label', arguments: { name, user_request } });
      expect(result.isError).toBe(true);
      expect(result.content[0].text).toContain('Ya existe una sección activa');
      expect(result.content[0].text).toContain('Pre-entreno');
      expect(result.content[0].text).not.toContain(user_request);
    });
    expect(labels.is).toHaveBeenCalledExactlyOnceWith('archived_at', null);
    expect(rpc).not.toHaveBeenCalled();
  });

  it.each([true, false])('sends only the name and relays the SQL result with created=%j', async (created) => {
    const name = 'Merienda';
    const user_request = '  Crea la sección “Merienda”.  ';
    rpc.mockResolvedValueOnce({ data: { name, created } });
    await from.withImplementation(mealLabels, async () => {
      const result = await client.callTool({ name: 'create_meal_label', arguments: { name: ` ${name} `, user_request } });
      expect(result.isError).not.toBe(true);
      expect(result.structuredContent).toEqual({ name, created });
      expect(result.content[0].text).not.toContain(user_request.trim());
    });
    expect(rpc).toHaveBeenCalledExactlyOnceWith('mcp_write', {
      p_tool: 'create_meal_label',
      p_payload: { name },
    });
  });

  it.each(['read', 'write'])('hides internal errors when section creation fails on %s', async (stage) => {
    const labels = mealLabels();
    const error = { message: 'INTERNAL_DETAIL' };
    const user_request = 'Crea la sección Merienda.';
    if (stage === 'read') labels.order.mockResolvedValueOnce({ error });
    else rpc.mockResolvedValueOnce({ error });
    await from.withImplementation(() => labels, async () => {
      const result = await client.callTool({ name: 'create_meal_label', arguments: { name: 'Merienda', user_request } });
      expect(result.isError).toBe(true);
      expect(result.content[0].text).toContain(stage === 'read' ? 'No se pudieron consultar las secciones' : 'No se pudo crear la sección');
      expect(result.content[0].text).not.toContain(error.message);
      expect(result.content[0].text).not.toContain(user_request);
    });
    expect(rpc).toHaveBeenCalledTimes(stage === 'read' ? 0 : 1);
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
