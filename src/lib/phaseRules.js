export function hasConfiguredRules(rules) {
  return !!(rules && ((rules.items && rules.items.length) || rules.kcal_min != null || rules.kcal_max != null || rules.paused_until));
}

export function storedPhaseRules(week) {
  return week?.find((row) => {
    const rules = row?.rules;
    return hasConfiguredRules(rules) || rules?.valid_until || rules?.transition?.kind === 'coupled_band' || rules?.review?.kind === 'energy_reference';
  })?.rules;
}
