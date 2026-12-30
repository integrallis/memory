"""Resource projection only; never selects or reduces the qualification population."""
import math


def project(pilot):
    if pilot.get('status') != 'pilot-complete' or pilot.get('commandsPerArm') != 20:
        raise ValueError('complete twenty-command pilot required')
    arms = pilot.get('armSeconds', {})
    if set(arms) != {'baseline', 'contended'}:
        raise ValueError('both pilot arms required')
    seconds = [*arms.values(), pilot.get('setupSeconds')]
    if any(type(x) not in (int, float) or not math.isfinite(x) or x <= 0 for x in seconds):
        raise ValueError('invalid resource observation')
    # Full 1,020-command trace, three pairs, plus setup. 50% contingency is fixed before pilot.
    return math.ceil(1.5 * (pilot['setupSeconds'] + 3 * (1020 / 20) * sum(arms.values())))


def require_capacity(pilot, *, source, hardware, budget_seconds):
    if pilot.get('sourceCommit') != source or pilot.get('hardware') != hardware:
        raise ValueError('pilot must use identical source and hardware')
    projected = project(pilot)
    if projected > budget_seconds - 3600:
        raise ValueError('pilot projection exceeds capacity including one-hour evidence reserve')
    return projected
