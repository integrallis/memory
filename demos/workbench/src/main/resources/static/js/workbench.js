/**
 * Agentic Memory Workbench - Frontend JavaScript
 */

// Global state
const WorkbenchState = {
    currentScenario: null,
    isExecuting: false,
    executionSteps: []
};

// Initialize on page load
document.addEventListener('DOMContentLoaded', function() {
    initializeWorkbench();
});

function initializeWorkbench() {
    // Set up HTMX event handlers
    setupHTMXEvents();

    // Initialize any mermaid diagrams
    if (typeof mermaid !== 'undefined') {
        mermaid.run();
    }
}

function setupHTMXEvents() {
    // Before request - show loading state
    document.body.addEventListener('htmx:beforeRequest', function(event) {
        const target = event.detail.target;
        if (target) {
            target.classList.add('htmx-request');
        }
    });

    // After request - hide loading state
    document.body.addEventListener('htmx:afterRequest', function(event) {
        const target = event.detail.target;
        if (target) {
            target.classList.remove('htmx-request');
        }
    });

    // Handle SSE events for scenario execution
    document.body.addEventListener('htmx:sseMessage', function(event) {
        handleSSEMessage(event);
    });

    // After swap - re-initialize dynamic components
    document.body.addEventListener('htmx:afterSwap', function(event) {
        // Re-run mermaid for new diagrams
        if (typeof mermaid !== 'undefined') {
            const newDiagrams = event.detail.target.querySelectorAll('.mermaid');
            if (newDiagrams.length > 0) {
                mermaid.run({ querySelector: '.mermaid' });
            }
        }
    });
}

function handleSSEMessage(event) {
    const message = event.detail.message;
    try {
        const data = JSON.parse(message);
        updateExecutionUI(data);
    } catch (e) {
        console.error('Failed to parse SSE message:', e);
    }
}

function updateExecutionUI(data) {
    const executionBody = document.getElementById('execution-steps');
    if (!executionBody) return;

    if (data.type === 'step') {
        addExecutionStep(executionBody, data);
    } else if (data.type === 'memory') {
        highlightMemory(data);
    } else if (data.type === 'complete') {
        markExecutionComplete();
    }
}

function addExecutionStep(container, step) {
    const stepEl = document.createElement('div');
    stepEl.className = `execution-step ${step.status || 'running'}`;
    stepEl.innerHTML = `
        <div class="step-header">
            <strong>${step.actor || 'System'}</strong>
            <span class="badge badge-${step.memoryType || 'info'}">${step.memoryType || 'action'}</span>
        </div>
        <div class="step-content">${step.message}</div>
    `;
    container.appendChild(stepEl);
    container.scrollTop = container.scrollHeight;
}

function highlightMemory(data) {
    const memoryEl = document.querySelector(`[data-memory-id="${data.id}"]`);
    if (memoryEl) {
        memoryEl.classList.add('highlighted');
        setTimeout(() => memoryEl.classList.remove('highlighted'), 2000);
    }
}

function markExecutionComplete() {
    WorkbenchState.isExecuting = false;
    const runButton = document.getElementById('run-scenario-btn');
    if (runButton) {
        runButton.disabled = false;
        runButton.textContent = 'Run Scenario';
    }
}

// Scenario selection
function selectScenario(scenarioId) {
    WorkbenchState.currentScenario = scenarioId;

    // Update UI to show selected state
    document.querySelectorAll('.scenario-card').forEach(card => {
        card.classList.remove('selected');
    });

    const selectedCard = document.querySelector(`[data-scenario-id="${scenarioId}"]`);
    if (selectedCard) {
        selectedCard.classList.add('selected');
    }
}

// Run scenario
function runScenario(scenarioId) {
    if (WorkbenchState.isExecuting) {
        console.log('Scenario already running');
        return;
    }

    WorkbenchState.isExecuting = true;
    WorkbenchState.currentScenario = scenarioId;
    WorkbenchState.executionSteps = [];

    // Clear previous execution steps
    const executionBody = document.getElementById('execution-steps');
    if (executionBody) {
        executionBody.innerHTML = '';
    }

    // Trigger HTMX request to start scenario
    htmx.ajax('POST', `/api/workbench/scenarios/${scenarioId}/run`, {
        target: '#execution-panel',
        swap: 'innerHTML'
    });
}

// Memory search
function searchMemories(query) {
    if (!query || query.trim().length < 2) return;

    htmx.ajax('POST', '/api/v1/memories/search', {
        target: '#memory-results',
        swap: 'innerHTML',
        values: {
            query: query,
            mode: 'HYBRID',
            limit: 20
        }
    });
}

// Format timestamp
function formatTimestamp(timestamp) {
    if (!timestamp) return '';
    const date = new Date(timestamp);
    return date.toLocaleString();
}

// Copy memory ID to clipboard
function copyMemoryId(id) {
    navigator.clipboard.writeText(id).then(() => {
        showToast('Memory ID copied to clipboard');
    });
}

// Simple toast notification
function showToast(message, type = 'info') {
    const toast = document.createElement('div');
    toast.className = `toast toast-${type}`;
    toast.textContent = message;
    toast.style.cssText = `
        position: fixed;
        bottom: 20px;
        right: 20px;
        padding: 12px 24px;
        background-color: var(--bg-card);
        border: 1px solid var(--border-color);
        border-radius: 8px;
        color: var(--text-primary);
        z-index: 1000;
        animation: slideIn 0.3s ease;
    `;
    document.body.appendChild(toast);

    setTimeout(() => {
        toast.style.animation = 'slideOut 0.3s ease';
        setTimeout(() => toast.remove(), 300);
    }, 3000);
}

// Add CSS for toast animations
const toastStyles = document.createElement('style');
toastStyles.textContent = `
    @keyframes slideIn {
        from { transform: translateX(100%); opacity: 0; }
        to { transform: translateX(0); opacity: 1; }
    }
    @keyframes slideOut {
        from { transform: translateX(0); opacity: 1; }
        to { transform: translateX(100%); opacity: 0; }
    }
`;
document.head.appendChild(toastStyles);
