from django.conf import settings
from django.urls import path
from django.views.generic import RedirectView
from django.contrib.auth import views as auth
from research import content_views, operations, reports, schools, views
urlpatterns = [path('healthz',views.health), path('readyz',views.ready), path('api/v1/research/enroll',views.enroll), path('api/v1/research/summaries',views.ingest), path('api/v1/research/withdraw',views.withdraw), path('research/',views.dashboard), path('research/secondary/',views.secondary_dashboard), path('accounts/login/',views.login), path('accounts/logout/',auth.LogoutView.as_view())]

urlpatterns += [
    path('team/practices/', content_views.practices, name='pilot-practices'),
    path('api/v1/pilot/practices', content_views.practice_pack),
]

urlpatterns += [
    path('schools/', schools.schools, name='pilot-schools'),
    path('schools/<int:school_id>/', schools.school_dashboard, name='pilot-school'),
    path('schools/<int:school_id>/observations/', schools.observers, name='pilot-observers'),
    path('schools/<int:school_id>/observations/<int:teacher_id>/new/', schools.observe, name='pilot-observe'),
    path('schools/<int:school_id>/observations/<int:teacher_id>/<int:observation_id>/', schools.observe, name='pilot-edit-observation'),
]

urlpatterns += [path('team/operations/', operations.dashboard, name='pilot-operations')]
urlpatterns += [
    path('team/report/', reports.team, name='pilot-team-report'),
    path('schools/<int:school_id>/report/', reports.school, name='pilot-school-report'),
]

urlpatterns += [path('pilot/', views.pilot_index, name='pilot-index')]

if settings.VERCEL_STAGING:
    from research.vercel_views import purge_rehearsal

    urlpatterns += [
        path('', RedirectView.as_view(pattern_name='pilot-index')),
        path('internal/vercel/purge', purge_rehearsal),
    ]
