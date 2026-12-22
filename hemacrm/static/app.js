document.addEventListener("submit", (event) => {
  const form = event.target;
  if (form.dataset.confirm && !confirm(form.dataset.confirm)) {
    event.preventDefault();
    return;
  }
  // После отправки, иначе значение нажатой кнопки не уйдёт
  setTimeout(() => form.querySelectorAll("button").forEach((b) => (b.disabled = true)));
});
// Возврат «назад» из кеша браузера: оживляем кнопки
addEventListener("pageshow", () =>
  document.querySelectorAll("button:disabled").forEach((b) => (b.disabled = false)),
);
