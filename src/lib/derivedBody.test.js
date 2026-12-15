import { test, expect } from 'vitest';
import { DASH_VARS_BY_KEY, DERIVED_BODY, derivedBodyMetrics } from './domain.js';

test('FFM/IMC/FFMI: caso canónico (altura del Perfil, 2º argumento)', () => {
  // peso 80, grasa 20%, altura 180cm → FFM=64, IMC=24.7, FFMI=19.8
  const d = derivedBodyMetrics({ peso_kg: 80, grasa_pct: 20 }, 180);
  expect(d.ffm_kg).toBe(64);
  expect(d.imc).toBe(24.7);   // 80/1.8² = 24.69
  expect(d.ffmi).toBe(19.8);  // 64/1.8² = 19.75
});

test('insumos faltantes → null por clave', () => {
  expect(derivedBodyMetrics({ peso_kg: 80, grasa_pct: 20 })).toEqual({ ffm_kg: 64, imc: null, ffmi: null }); // sin altura
  expect(derivedBodyMetrics({ peso_kg: 80 }, 180).ffm_kg).toBe(null); // sin grasa
  expect(derivedBodyMetrics({}).imc).toBe(null);
  // altura_cm dentro del jsonb ya NO alimenta las derivadas (vive en el Perfil)
  expect(derivedBodyMetrics({ peso_kg: 80, grasa_pct: 20, altura_cm: 180 }).imc).toBe(null);
});

test('ffmi conserva su clave, se identifica sin normalizar y declara las fuentes', () => {
  const metric = DERIVED_BODY.find(({ key }) => key === 'ffmi');
  expect(metric.label).toBe('FFMI sin normalizar');
  expect(DASH_VARS_BY_KEY.ffmi.label).toBe(metric.label);
  expect(metric.formula).toContain('Peso y grasa de Medidas, altura del Perfil');
  expect(metric.formula).toContain('FFMI normalizado de la BIA');
  expect(derivedBodyMetrics({ peso_kg: 80, grasa_pct: 20 }, 175).ffmi).toBe(20.9);
});

test('strings (los inputs guardan strings)', () => {
  expect(derivedBodyMetrics({ peso_kg: '80', grasa_pct: '20' }, '180').ffm_kg).toBe(64);
  expect(derivedBodyMetrics({ peso_kg: '80', grasa_pct: '20' }, '180').imc).toBe(24.7);
});
