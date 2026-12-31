"""Resource projection only; never selects or reduces the qualification population."""
import math

# Frozen trace plans. 'original' is PROTOCOL.md; 'short' is PROTOCOL-short.md, frozen before its
# data. Each plan runs three baseline/contended pairs; only the trace length and the observed-overlap
# floor (20% of the measured writes per method in both plans) differ.
PLANS = {
    'original': {'warmup': 20, 'measured': 1000, 'minimumOverlap': 100},
    'short': {'warmup': 10, 'measured': 200, 'minimumOverlap': 20},
}


def plan(name):
    if name not in PLANS:
        raise ValueError('unknown trace plan: ' + str(name))
    return PLANS[name]


def project(pilot):
    if pilot.get('status') != 'pilot-complete' or pilot.get('commandsPerArm') != 20:
        raise ValueError('complete twenty-command pilot required')
    chosen = plan(pilot.get('plan', 'original'))
    arms = pilot.get('armSeconds', {})
    if set(arms) != {'baseline', 'contended'}:
        raise ValueError('both pilot arms required')
    seconds = [*arms.values(), pilot.get('setupSeconds')]
    if any(type(x) not in (int, float) or not math.isfinite(x) or x <= 0 for x in seconds):
        raise ValueError('invalid resource observation')
    commands = chosen['warmup'] + chosen['measured']
    # Full trace, three pairs, plus setup. 50% contingency is fixed before pilot.
    return math.ceil(1.5 * (pilot['setupSeconds'] + 3 * (commands / 20) * sum(arms.values())))


def require_capacity(pilot, *, source, hardware, budget_seconds, plan='original'):
    if pilot.get('sourceCommit') != source or pilot.get('hardware') != hardware:
        raise ValueError('pilot must use identical source and hardware')
    if pilot.get('plan', 'original') != plan:
        raise ValueError('pilot was projected for a different trace plan')
    projected = project(pilot)
    if projected > budget_seconds - 3600:
        raise ValueError('pilot projection exceeds capacity including one-hour evidence reserve')
    return projected
