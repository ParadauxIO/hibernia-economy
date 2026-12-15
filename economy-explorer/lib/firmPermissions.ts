// These inclusive tiers mirror RolePermission.grants and firm_treasury_access.
const sources: Record<string, string[]> = {
  'money.spend': ['money.authorize'],
  'finance.read': ['money.spend', 'money.authorize'],
  'finance.balance': ['finance.read', 'money.spend', 'money.authorize'],
  'finance.history': ['finance.read', 'money.spend', 'money.authorize'],
};

export function grantSources(node: string) {
  return [node, ...(Object.hasOwn(sources, node) ? sources[node] : [])];
}
