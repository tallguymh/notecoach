# Heroku process type (fallback host). api-service serves on $PORT and reads
# NOTECOACH_API_KEY / DATABASE_URL from the environment (both set by
# deploy/heroku-deploy.sh). See deploy/README.md -> "Heroku fallback".
web: sh -c 'cd api-service && exec uvicorn server:app --host 0.0.0.0 --port "$PORT"'
