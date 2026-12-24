
export default function showError(view, error) {
    const errorEl = view.querySelector('#error');
    if (!errorEl) {
        console.error("No error element found");
        return;
    }
    if(!error||error==""){
        errorEl.textContent = '';
        errorEl.style.display = 'none';
    } else{
        errorEl.textContent = error.message || error.toString();
        errorEl.style.display = 'block';
        errorEl.scrollIntoView({ behavior: 'smooth', block: 'center' }); 
        console.error("Error:", error);
    }
    
}