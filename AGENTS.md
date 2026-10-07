# Project UI feedback rule

- Show user-facing operation success, failure, and input-validation messages as concise Vietnamese Android toasts with a short duration. Reuse a shared feedback helper for each Android UI surface; `MainActivity` currently centralizes this in `showToast` and `showFailureToast`.
- Do not place transient operation results or errors in form feedback labels, status text, list placeholders, or button labels.
- Keep persistent account/connection state, empty states, explanatory help, and in-progress/loading feedback in the UI when they are needed to complete or understand the current screen.
- Keep blocking security warnings and confirmations in dialogs when the user must review them before proceeding.
- Keep toast copy short, specific, and understandable. Do not expose raw exception text or technical backend details to users.
