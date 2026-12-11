const { z } = require('zod');

// Formats a ZodError into a short, user-facing message — never leaks the
// raw zod error object/stack, just "<path>: <message>" pairs.
function formatZodError(error) {
  return error.issues
    .map(issue => {
      const path = issue.path && issue.path.length ? issue.path.join('.') : null;
      return path ? `${path}: ${issue.message}` : issue.message;
    })
    .join('; ');
}

// validateBody(schema) -> (req, res, next)
//
// Parses req.body against a zod schema. On success, req.body is replaced
// with the parsed (and possibly coerced/defaulted) value and control passes
// to the next middleware. On failure, responds 400 with a short, readable
// `error` string built from the schema's validation issues — never the raw
// zod error/stack.
function validateBody(schema) {
  return function (req, res, next) {
    const result = schema.safeParse(req.body || {});
    if (!result.success) {
      return res.status(400).json({ error: formatZodError(result.error) });
    }
    req.body = result.data;
    next();
  };
}

module.exports = { validateBody, z };
