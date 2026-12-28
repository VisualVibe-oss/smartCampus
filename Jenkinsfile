// SmartCampus-Demo : agent Windows local avec Docker Desktop et Java 21.
// Le namespace smartcampus-demo et ses trois deployments existent deja.
pipeline {
    agent { label 'built-in' }
    options {
        skipDefaultCheckout(true)
        disableConcurrentBuilds()
        skipStagesAfterUnstable()
        timeout(time: 40, unit: 'MINUTES')
    }
    // Jenkins local : verifier GitHub toutes les deux minutes.
    triggers { pollSCM('H/2 * * * *') }
    environment {
        KUBE = 'kubectl --context docker-desktop -n smartcampus-demo'
        NEXT_TELEMETRY_DISABLED = '1'
    }
    stages {
        stage('1. Git') {
            steps {
                script {
                    def gitInfo = checkout scm
                    env.SOURCE_BRANCH = gitInfo.GIT_BRANCH
                    env.REVISION = gitInfo.GIT_COMMIT
                    env.IMAGE_TAG = "ci-${env.BUILD_NUMBER}-${env.REVISION}"
                }
                echo "Branche : ${env.SOURCE_BRANCH} | Commit : ${env.REVISION}"
            }
        }
        stage('2. Backend - Maven et PostgreSQL') {
            steps {
                dir('backend/demo') {
                    bat 'mvnw.cmd -B clean verify -Ppostgres-it'
                }
            }
            post {
                always {
                    junit testResults: 'backend/demo/target/*-reports/TEST-*.xml'
                }
            }
        }
        stage('3. Frontend - Next.js') {
            steps {
                dir('frontend') {
                    bat 'npm.cmd ci'
                    bat 'npm.cmd run typecheck'
                    bat 'npm.cmd run lint'
                    bat 'npm.cmd test -- --maxWorkers=2'
                    bat 'npm.cmd run build'
                }
            }
        }
        stage('4. Terraform - validation sans apply') {
            steps {
                // Une seconde tentative en cas de panne du registre HashiCorp.
                retry(2) {
                    bat 'powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File backend/scripts/ci-terraform-validate.ps1'
                }
            }
        }
        stage('5. Docker - deux images locales') {
            steps {
                // Le contexte Git exclut node_modules, .next et les fichiers locaux.
                bat 'git archive --format=tar --output=ci-sources.tar %REVISION% -- backend frontend .dockerignore'
                bat 'docker build -f backend/Dockerfile --build-arg VCS_REF=%REVISION% --build-arg IMAGE_VERSION=%IMAGE_TAG% -t smartcampus-backend:%IMAGE_TAG% - < ci-sources.tar'
                bat 'docker build -f frontend/Dockerfile --build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80 -t smartcampus-frontend:%IMAGE_TAG% - < ci-sources.tar'
            }
        }
        stage('6. Kubernetes - mise a jour de la demo') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                // Verifier les deux cibles avant de modifier la premiere.
                bat '%KUBE% get deployment smartcampus smartcampus-frontend'
                bat '%KUBE% set image deployment/smartcampus smartcampus=smartcampus-backend:%IMAGE_TAG%'
                bat '%KUBE% rollout status deployment/smartcampus --timeout=240s'
                bat '%KUBE% set image deployment/smartcampus-frontend smartcampus-frontend=smartcampus-frontend:%IMAGE_TAG%'
                bat '%KUBE% rollout status deployment/smartcampus-frontend --timeout=240s'
            }
        }
        stage('7. Verification du site et de son API') {
            when { environment name: 'SOURCE_BRANCH', value: 'origin/main' }
            steps {
                bat '%KUBE% get pods'
                // Depuis Next.js, /login doit repondre 200 et /api/auth/me sans session 401.
                bat '''%KUBE% exec deployment/smartcampus-frontend -- node -e "fetch('http://127.0.0.1:3000/login',{redirect:'manual'}).then(r=>{console.log('Login HTTP',r.status);if(r.status!==200)process.exit(1)})"'''
                bat '''%KUBE% exec deployment/smartcampus-frontend -- node -e "fetch('http://127.0.0.1:3000/api/auth/me',{redirect:'manual'}).then(r=>{console.log('API HTTP',r.status);if(r.status!==401)process.exit(1)})"'''
            }
        }
    }
}
